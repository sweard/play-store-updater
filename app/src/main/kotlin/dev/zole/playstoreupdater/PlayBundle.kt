package dev.zole.playstoreupdater

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONObject

internal object PlayBundle {
    const val PACKAGE = "com.android.vending"
    const val INSTALL_RESULT = "dev.zole.playstoreupdater.INSTALL_RESULT"
    const val PREFS = "updates"
    const val SESSION_ID = "session_id"
    const val INSTALL_VERSION = "install_version"
    const val FIRST_INSTALL = "first_install"
    const val INSTALL_MESSAGE = "install_message"

    private const val MAX_SPLITS = 128
    private const val MAX_EXPANDED = 320L * 1024 * 1024
    private const val VERIFY_PREFIX = "verify-"
    private const val VERIFY_SUFFIX = ".apk"
    private val apkName = Regex("""[A-Za-z0-9_.-]+\.apk""")
    private val abiSplit = Regex(
        """(?:^split_config\.|\.config\.)(arm64_v8a|armeabi(?:_v7a)?|x86(?:_64)?|riscv64|mips(?:64)?)\.apk$""",
    )

    // Original Google Play release certificate and root of its verified signing lineage.
    private const val GOOGLE_PLAY_CERT_SHA256 =
        "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"
    private var startupCleanupDone = false

    data class Ready(
        val versionName: String,
        val versionCode: Long,
        val minApi: Int,
        val apks: List<String>,
        val firstInstall: Boolean,
    )

    @Synchronized
    fun cleanInterruptedWork(partialDownload: File, cacheDir: File) {
        // A recreated activity can share this process with work from an earlier activity.
        if (startupCleanupDone) return
        deleteTemporaryFile(partialDownload)
        cacheDir.listFiles { _, name ->
            name.startsWith(VERIFY_PREFIX) && name.endsWith(VERIFY_SUFFIX)
        }?.forEach(::deleteTemporaryFile)
        startupCleanupDone = true
    }

    private fun deleteTemporaryFile(file: File) {
        if (file.isFile && !file.delete()) {
            Log.w("PlayStoreUpdater", "Could not clean temporary file " + file.name)
        }
    }

    fun installed(context: Context): PackageInfo? {
        return try {
            context.packageManager.getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    fun preferredAbi(): String? = Build.SUPPORTED_ABIS.firstOrNull()

    fun verify(context: Context, archive: File, expected: MirrorClient.Variant? = null): Ready {
        val deviceAbi = preferredAbi() ?: throw IOException("无法读取本机 CPU 架构。")
        if (archive.length() > MirrorClient.MAX_BUNDLE) throw IOException("APKM 文件超出大小上限。")
        val current = installed(context)
        return ZipFile(archive).use { zip ->
            val info = readMetadata(zip)
            val arches = info.getJSONArray("arches")
            val version = info.getLong("versioncode")
            val minApi = info.getInt("min_api")
            if (info.optString("pname") != PACKAGE || arches.length() != 1 ||
                deviceAbi != MirrorClient.androidAbi(arches.getString(0))
            ) {
                throw IOException("文件必须是 Google Play 商店的 $deviceAbi 单架构 APKM。")
            }
            if (minApi !in 1..Build.VERSION.SDK_INT) {
                throw IOException("该 APKM 的最低系统要求为 API $minApi。")
            }
            if (expected != null && (version != expected.versionCode || minApi != expected.minApi)) {
                throw IOException("APKM 的版本代码或系统要求与 APKMirror 页面不一致。")
            }
            val installedVersion = current?.longVersionCode
            if (installedVersion != null && version <= installedVersion) {
                throw IOException("APKM 版本代码 $version 未高于本机 $installedVersion。")
            }

            val entries = apkEntries(zip, deviceAbi)
            val base = File.createTempFile(VERIFY_PREFIX, VERIFY_SUFFIX, context.cacheDir)
            try {
                zip.getInputStream(zip.getEntry("base.apk")).use { input ->
                    base.outputStream().use { output -> MirrorClient.transfer(input, output, MAX_EXPANDED) }
                }
                val candidate = context.packageManager.getPackageArchiveInfo(
                    base.path, PackageManager.GET_SIGNING_CERTIFICATES,
                )
                if (candidate == null || candidate.packageName != PACKAGE ||
                    candidate.longVersionCode != version || candidate.applicationInfo?.minSdkVersion != minApi
                ) {
                    throw IOException("基础 APK 的包名、版本代码或系统要求校验失败。")
                }

                if (current == null) {
                    if (!hasGooglePlaySigningRoot(candidate.signingInfo)) {
                        throw IOException("首次安装需要使用 Google Play 官方签名的 APKM。")
                    }
                } else if (!signatureMatches(current.signingInfo, candidate.signingInfo)) {
                    throw IOException("APK 签名与本机 Google Play 不兼容。")
                }
                Ready(candidate.versionName ?: version.toString(), version, minApi, entries, current == null)
            } finally {
                base.delete()
            }
        }
    }

    private fun readMetadata(zip: ZipFile): JSONObject {
        val entry = zip.getEntry("info.json")
        if (entry == null || entry.isDirectory) throw IOException("文件缺少 APKM 元数据。")
        val bytes = ByteArrayOutputStream()
        zip.getInputStream(entry).use { input -> MirrorClient.transfer(input, bytes, 64 * 1024L) }
        return JSONObject(String(bytes.toByteArray(), Charsets.UTF_8))
    }

    private fun apkEntries(zip: ZipFile, deviceAbi: String): List<String> {
        val splitAbi = deviceAbi.replace('-', '_')
        val names = LinkedHashSet<String>()
        var total = 0L
        var metadataSeen = false
        for (entry in zip.entries().asSequence()) {
            val name = entry.name
            if (name == "info.json") {
                if (metadataSeen) throw IOException("APKM 中有重复的元数据。")
                metadataSeen = true
            }
            if (!name.endsWith(".apk")) continue
            if (!apkName.matches(name) || !names.add(name) || entry.isDirectory ||
                entry.size < 1 || entry.size > MAX_EXPANDED - total
            ) {
                throw IOException("APKM 中存在无效或重复的 APK 条目。")
            }
            val entryAbi = abiSplit.find(name)?.groupValues?.get(1)
            if (entryAbi != null && entryAbi != splitAbi) throw IOException("APKM 含有其他 CPU 架构。")
            total += entry.size
            if (names.size > MAX_SPLITS) throw IOException("APKM 的拆分 APK 数量超过上限。")
        }
        if (!names.remove("base.apk") || "split_config.$splitAbi.apk" !in names) {
            throw IOException("APKM 缺少基础 APK 或 $deviceAbi 拆分 APK。")
        }
        return listOf("base.apk") + names
    }

    private fun signatureMatches(installed: SigningInfo?, candidate: SigningInfo?): Boolean {
        val currentCerts = installed?.apkContentsSigners?.toSet().orEmpty()
        val candidateCerts = candidate?.apkContentsSigners?.toSet().orEmpty()
        if (currentCerts.isEmpty() || candidateCerts.isEmpty()) return false
        if (currentCerts == candidateCerts) return true
        if (currentCerts.size != 1 || candidateCerts.size != 1) return false
        return candidate?.signingCertificateHistory?.contains(currentCerts.single()) == true
    }

    private fun hasGooglePlaySigningRoot(candidate: SigningInfo?): Boolean {
        if (candidate == null || candidate.hasMultipleSigners()) return false
        val root = candidate.signingCertificateHistory?.firstOrNull() ?: return false
        val digest = MessageDigest.getInstance("SHA-256").digest(root.toByteArray())
        return GOOGLE_PLAY_CERT_SHA256 == BigInteger(1, digest).toString(16)
    }

    fun installSuccessMessage(firstInstall: Boolean): String =
        if (firstInstall) "Google Play 商店已安装。" else "Google Play 商店已更新。"

    fun install(context: Context, archive: File, ready: Ready) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(PACKAGE)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }

        val sessionId = installer.createSession(params)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var committed = false
        try {
            ZipFile(archive).use { zip ->
                installer.openSession(sessionId).use { session ->
                    var remaining = MAX_EXPANDED
                    for (name in ready.apks) {
                        val entry = zip.getEntry(name) ?: throw IOException("APKM 中缺少 $name。")
                        zip.getInputStream(entry).use { input ->
                            session.openWrite(name, 0, entry.size).use { output ->
                                val copied = MirrorClient.transfer(input, output, remaining)
                                if (copied != entry.size) throw IOException("APK 条目不完整。")
                                remaining -= copied
                                session.fsync(output)
                            }
                        }
                    }

                    val saved = prefs.edit().putInt(SESSION_ID, sessionId)
                        .putLong(INSTALL_VERSION, ready.versionCode)
                        .putBoolean(FIRST_INSTALL, ready.firstInstall)
                        .remove(INSTALL_MESSAGE).commit()
                    if (!saved) throw IOException("无法保存安装会话状态。")

                    val callback = Intent(context, InstallReceiver::class.java).setAction(INSTALL_RESULT)
                    var flags = PendingIntent.FLAG_UPDATE_CURRENT
                    if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
                    val status = PendingIntent.getBroadcast(context, sessionId, callback, flags)
                    session.commit(status.intentSender)
                    committed = true
                }
            }
        } finally {
            if (!committed) {
                installer.abandonSession(sessionId)
                prefs.edit().remove(SESSION_ID).apply()
            }
        }
    }
}
