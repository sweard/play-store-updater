package dev.sbwoan.playstoreupdater;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class PlayBundle {
    static final String PACKAGE = "com.android.vending";
    static final String INSTALL_RESULT = "dev.sbwoan.playstoreupdater.INSTALL_RESULT";
    static final String PREFS = "updates";
    static final String SESSION_ID = "session_id";
    static final String INSTALL_VERSION = "install_version";
    static final String FIRST_INSTALL = "first_install";
    static final String INSTALL_MESSAGE = "install_message";

    private static final int MAX_SPLITS = 128;
    private static final long MAX_EXPANDED = 320L * 1024 * 1024;
    private static final String VERIFY_PREFIX = "verify-";
    private static final String VERIFY_SUFFIX = ".apk";
    private static final Pattern ABI_SPLIT = Pattern.compile(
            "(?:^split_config\\.|\\.config\\.)(arm64_v8a|armeabi(?:_v7a)?|x86(?:_64)?|riscv64|mips(?:64)?)\\.apk$");
    // Original Google Play release certificate, also the root of its verified signing lineage.
    private static final String GOOGLE_PLAY_CERT_SHA256 =
            "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83";
    private static boolean startupCleanupDone;

    record Ready(String versionName, long versionCode, int minApi, List<String> apks, boolean firstInstall) { }

    static synchronized void cleanInterruptedWork(File partialDownload, File cacheDir) {
        // A recreated activity can share this process with work from an earlier activity.
        if (startupCleanupDone) return;
        deleteTemporaryFile(partialDownload);
        File[] verificationFiles = cacheDir.listFiles((dir, name) ->
                name.startsWith(VERIFY_PREFIX) && name.endsWith(VERIFY_SUFFIX));
        if (verificationFiles != null) {
            for (File file : verificationFiles) deleteTemporaryFile(file);
        }
        startupCleanupDone = true;
    }

    private static void deleteTemporaryFile(File file) {
        if (file.isFile() && !file.delete()) {
            Log.w("PlayStoreUpdater", "Could not clean temporary file " + file.getName());
        }
    }

    static PackageInfo installed(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException exception) {
            return null;
        }
    }

    static String preferredAbi() {
        return Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : null;
    }

    static Ready verify(Context context, File archive, MirrorClient.Variant expected) throws Exception {
        String deviceAbi = preferredAbi();
        if (deviceAbi == null) throw new IOException("无法读取本机 CPU 架构。");
        if (archive.length() > MirrorClient.MAX_BUNDLE) throw new IOException("APKM 文件超出大小上限。");
        PackageInfo current = installed(context);
        try (ZipFile zip = new ZipFile(archive)) {
            JSONObject info = readMetadata(zip);
            JSONArray arches = info.getJSONArray("arches");
            long version = info.getLong("versioncode");
            int minApi = info.getInt("min_api");
            if (!PACKAGE.equals(info.optString("pname"))
                    || arches.length() != 1 || !deviceAbi.equals(MirrorClient.androidAbi(arches.getString(0)))) {
                throw new IOException("文件必须是 Google Play 商店的 " + deviceAbi + " 单架构 APKM。");
            }
            if (minApi > Build.VERSION.SDK_INT || minApi < 1) {
                throw new IOException("该 APKM 的最低系统要求为 API " + minApi + "。");
            }
            if (expected != null && (version != expected.versionCode() || minApi != expected.minApi())) {
                throw new IOException("APKM 的版本代码或系统要求与 APKMirror 页面不一致。");
            }
            if (current != null && version <= current.getLongVersionCode()) {
                throw new IOException("APKM 版本代码 " + version + " 未高于本机 " + current.getLongVersionCode() + "。");
            }

            List<String> entries = apkEntries(zip, deviceAbi);
            File base = File.createTempFile(VERIFY_PREFIX, VERIFY_SUFFIX, context.getCacheDir());
            try {
                try (InputStream input = zip.getInputStream(zip.getEntry("base.apk"));
                     OutputStream output = new FileOutputStream(base)) {
                    MirrorClient.transfer(input, output, MAX_EXPANDED, null);
                }
                PackageInfo candidate = context.getPackageManager().getPackageArchiveInfo(
                        base.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
                if (candidate == null || candidate.applicationInfo == null
                        || !PACKAGE.equals(candidate.packageName)
                        || candidate.getLongVersionCode() != version
                        || candidate.applicationInfo.minSdkVersion != minApi) {
                    throw new IOException("基础 APK 的包名、版本代码或系统要求校验失败。");
                }
                if (current == null) {
                    if (!hasGooglePlaySigningRoot(candidate.signingInfo)) {
                        throw new IOException("首次安装需要使用 Google Play 官方签名的 APKM。");
                    }
                } else if (!signatureMatches(current.signingInfo, candidate.signingInfo)) {
                    throw new IOException("APK 签名与本机 Google Play 不兼容。");
                }
                return new Ready(candidate.versionName, version, minApi, entries, current == null);
            } finally {
                base.delete();
            }
        }
    }

    private static JSONObject readMetadata(ZipFile zip) throws Exception {
        ZipEntry entry = zip.getEntry("info.json");
        if (entry == null || entry.isDirectory()) throw new IOException("文件缺少 APKM 元数据。");
        try (InputStream input = zip.getInputStream(entry)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            MirrorClient.transfer(input, bytes, 64 * 1024, null);
            return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    private static List<String> apkEntries(ZipFile zip, String deviceAbi) throws IOException {
        String splitAbi = deviceAbi.replace('-', '_');
        List<String> entries = new ArrayList<>();
        Set<String> names = new HashSet<>();
        long total = 0;
        boolean metadata = false;
        var all = zip.entries();
        while (all.hasMoreElements()) {
            ZipEntry entry = all.nextElement();
            String name = entry.getName();
            if (name.equals("info.json")) {
                if (metadata) throw new IOException("APKM 中有重复的元数据。");
                metadata = true;
            }
            if (!name.endsWith(".apk")) continue;
            if (!name.matches("[A-Za-z0-9_.-]+\\.apk") || !names.add(name) || entry.isDirectory()
                    || entry.getSize() < 1 || entry.getSize() > MAX_EXPANDED - total) {
                throw new IOException("APKM 中存在无效或重复的 APK 条目。");
            }
            var abiSplit = ABI_SPLIT.matcher(name);
            if (abiSplit.find() && !splitAbi.equals(abiSplit.group(1))) {
                throw new IOException("APKM 含有其他 CPU 架构。");
            }
            total += entry.getSize();
            entries.add(name);
            if (entries.size() > MAX_SPLITS) throw new IOException("APKM 的拆分 APK 数量超过上限。");
        }
        if (!names.contains("base.apk") || !names.contains("split_config." + splitAbi + ".apk")) {
            throw new IOException("APKM 缺少基础 APK 或 " + deviceAbi + " 拆分 APK。");
        }
        entries.remove("base.apk");
        entries.add(0, "base.apk");
        return entries;
    }

    private static boolean signatureMatches(SigningInfo installed, SigningInfo candidate) {
        if (installed == null || candidate == null) return false;
        Set<Signature> currentCerts = new HashSet<>(Arrays.asList(installed.getApkContentsSigners()));
        Set<Signature> candidateCerts = new HashSet<>(Arrays.asList(candidate.getApkContentsSigners()));
        if (currentCerts.isEmpty() || candidateCerts.isEmpty()) return false;
        if (currentCerts.equals(candidateCerts)) return true;
        if (currentCerts.size() != 1 || candidateCerts.size() != 1) return false;
        Signature[] history = candidate.getSigningCertificateHistory();
        return history != null && Arrays.asList(history).containsAll(currentCerts);
    }

    private static boolean hasGooglePlaySigningRoot(SigningInfo candidate) throws NoSuchAlgorithmException {
        if (candidate == null || candidate.hasMultipleSigners()) return false;
        Signature[] lineage = candidate.getSigningCertificateHistory();
        if (lineage == null || lineage.length == 0) return false;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(lineage[0].toByteArray());
        return GOOGLE_PLAY_CERT_SHA256.equals(new BigInteger(1, digest).toString(16));
    }

    static String installSuccessMessage(boolean firstInstall) {
        return firstInstall ? "Google Play 商店已安装。" : "Google Play 商店已更新。";
    }

    static void install(Context context, File archive, Ready ready) throws Exception {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(PACKAGE);
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        }

        int sessionId = installer.createSession(params);
        boolean committed = false;
        try (ZipFile zip = new ZipFile(archive); PackageInstaller.Session session = installer.openSession(sessionId)) {
            long remaining = MAX_EXPANDED;
            for (String name : ready.apks()) {
                ZipEntry entry = zip.getEntry(name);
                try (InputStream input = zip.getInputStream(entry);
                     OutputStream output = session.openWrite(name, 0, entry.getSize())) {
                    long copied = MirrorClient.transfer(input, output, remaining, null);
                    if (copied != entry.getSize()) throw new IOException("APK 条目不完整。");
                    remaining -= copied;
                    session.fsync(output);
                }
            }
            var prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!prefs.edit().putInt(SESSION_ID, sessionId).putLong(INSTALL_VERSION, ready.versionCode())
                    .putBoolean(FIRST_INSTALL, ready.firstInstall()).remove(INSTALL_MESSAGE).commit()) {
                throw new IOException("无法保存安装会话状态。");
            }
            Intent callback = new Intent(context, InstallReceiver.class).setAction(INSTALL_RESULT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent status = PendingIntent.getBroadcast(context, sessionId, callback, flags);
            session.commit(status.getIntentSender());
            committed = true;
        } finally {
            if (!committed) {
                installer.abandonSession(sessionId);
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(SESSION_ID).apply();
            }
        }
    }
}
