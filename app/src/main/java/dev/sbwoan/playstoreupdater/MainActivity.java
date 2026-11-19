package dev.sbwoan.playstoreupdater;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.WebSettings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String TAG = "PlayStoreUpdater";
    private static final int PICK_APKM = 1;
    private static final int UNKNOWN_SOURCES = 2;
    private static final int BG = 0xfff4f7f5;
    private static final int TEXT = 0xff142620;
    private static final int MUTED = 0xff455e54;
    private static final int ACCENT = 0xff006c58;

    private static WeakReference<MainActivity> active = new WeakReference<>(null);

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TextView installedVersion;
    private TextView installedDevice;
    private TextView updateVersion;
    private TextView status;
    private ProgressBar progress;
    private Button checkButton;
    private Button installButton;
    private Button importButton;
    private File archive;
    private File temporary;
    private MirrorClient mirror;
    private PlayBundle.Ready ready;
    private boolean busy;
    private boolean visible;
    private String sourceUrl = MirrorClient.LIST_URL;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        active = new WeakReference<>(this);
        archive = new File(getFilesDir(), "update.apkm");
        temporary = new File(getFilesDir(), "update.part");
        worker.execute(() -> PlayBundle.cleanInterruptedWork(temporary, getCacheDir()));
        mirror = new MirrorClient(WebSettings.getDefaultUserAgent(this));
        buildScreen();
        String result = reconcileInstallResult(refreshInstalled(), false);
        if (result != null) setStatus(result);
        if (archive.isFile()) restoreArchive(result);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        PackageInfo current = refreshInstalled();
        if (!busy) reconcileInstallResult(current, true);
    }

    @Override
    protected void onPause() {
        visible = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (active.get() == this) active.clear();
        worker.shutdownNow();
        super.onDestroy();
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);

        LinearLayout content = column();
        content.setPadding(dp(22), dp(24), dp(22), dp(20));
        ScrollView.LayoutParams full = new ScrollView.LayoutParams(-1, -2);
        full.gravity = Gravity.CENTER_HORIZONTAL;
        scroll.addView(content, full);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(scroll);

        TextView title = text("Play 商店更新", 30, TEXT, true);
        title.setAccessibilityHeading(true);
        content.addView(title);

        LinearLayout current = card(0xffffffff);
        heading(current, "本机版本");
        installedVersion = text("正在读取…", 20, TEXT, true);
        add(current, installedVersion, 8);
        installedDevice = text("", 14, MUTED, false);
        add(current, installedDevice, 6);
        add(content, current, 24);

        LinearLayout update = card(0xffe5f2eb);
        heading(update, "更新状态");
        updateVersion = text("", 19, TEXT, true);
        updateVersion.setVisibility(View.GONE);
        add(update, updateVersion, 8);
        status = text("可以检查 APKMirror 上的最新版本。", 15, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(update, status, 8);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        add(update, progress, 10);
        add(content, update, 12);

        checkButton = button("检查并下载更新", true);
        checkButton.setOnClickListener(view -> checkForUpdate());
        add(content, checkButton, 20);
        installButton = button("安装更新", true);
        installButton.setOnClickListener(view -> requestInstall());
        installButton.setVisibility(View.GONE);
        add(content, installButton, 8);

        importButton = button("导入 APKM 文件", false);
        importButton.setOnClickListener(view -> openFilePicker());
        add(content, importButton, 12);
        Button source = button("在浏览器中打开 APKMirror", false);
        source.setOnClickListener(view -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(sourceUrl)));
            } catch (ActivityNotFoundException exception) {
                setStatus("未找到可打开 APKMirror 的浏览器。");
            }
        });
        add(content, source, 4);
    }

    private void checkForUpdate() {
        if (busy) return;
        refreshInstalled();
        String deviceAbi = PlayBundle.preferredAbi();
        if (deviceAbi == null) {
            setStatus("无法读取本机 CPU 架构。");
            return;
        }
        sourceUrl = MirrorClient.LIST_URL;
        PlayBundle.Ready cached = ready;
        setBusy(true);
        setStatus("正在检查 APKMirror 的最新发布版本…");
        worker.execute(() -> {
            try {
                MirrorClient.Release release = mirror.latestRelease();
                MirrorClient.Variant variant = mirror.bestVariant(release, Build.VERSION.SDK_INT, deviceAbi);
                if (variant == null) {
                    finish("最新发布版没有适合本机的 " + deviceAbi + " 单架构 APKM。");
                    return;
                }
                post(() -> {
                    sourceUrl = variant.url().toString();
                    showVersion(variant.name(), variant.versionCode(), variant.minApi());
                });
                PackageInfo current = PlayBundle.installed(this);
                if (current != null && variant.versionCode() <= current.getLongVersionCode()) {
                    finish("本机版本已是所选版本或更高。");
                    return;
                }
                if (archive.isFile() && cached != null && cached.versionCode() == variant.versionCode()) {
                    post(() -> showReady(cached));
                    return;
                }
                post(() -> setStatus(current == null ? "正在下载 Google Play 安装包…" : "发现更新，正在下载 APKM…"));
                long[] lastRefresh = {0};
                mirror.download(variant, temporary, bytes -> {
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastRefresh[0] < 450) return;
                    lastRefresh[0] = now;
                    post(() -> setStatus(String.format(Locale.ROOT,
                            "正在下载 APKM · %.1f MB", bytes / (1024.0 * 1024.0))));
                });
                verifyAndKeep(variant);
            } catch (Exception exception) {
                fail("更新检查或下载失败", exception);
            } finally {
                temporary.delete();
            }
        });
    }

    private void verifyAndKeep(MirrorClient.Variant variant) throws Exception {
        post(() -> setStatus("正在核对 APKM 版本与签名…"));
        PlayBundle.Ready checked = PlayBundle.verify(this, temporary, variant);
        if (!temporary.renameTo(archive)) throw new IOException("无法保存已下载的 APKM。");
        post(() -> showReady(checked));
    }

    private void restoreArchive(String previousMessage) {
        setBusy(true);
        worker.execute(() -> {
            try {
                PlayBundle.Ready checked = PlayBundle.verify(this, archive, null);
                post(() -> {
                    showReady(checked);
                    if (previousMessage != null) setStatus(previousMessage);
                });
            } catch (Exception exception) {
                archive.delete();
                finish(previousMessage == null ? "可以检查 APKMirror 上的最新版本。" : previousMessage);
            }
        });
    }

    private void openFilePicker() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(picker, PICK_APKM);
        } catch (ActivityNotFoundException exception) {
            setStatus("未找到可用的文件选择器。");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_APKM && result == RESULT_OK && data != null && data.getData() != null && !busy) {
            importFile(data.getData());
        } else if (request == UNKNOWN_SOURCES && ready != null && !busy) {
            if (getPackageManager().canRequestPackageInstalls()) {
                prepareInstall();
            } else {
                setStatus("安装权限尚未开启。APKM 已保留，可稍后重试。");
            }
        }
    }

    private void importFile(Uri uri) {
        setBusy(true);
        setStatus("正在读取所选 APKM…");
        worker.execute(() -> {
            try {
                try (InputStream input = getContentResolver().openInputStream(uri);
                     FileOutputStream output = new FileOutputStream(temporary)) {
                    if (input == null) throw new IOException("无法读取所选文件。");
                    MirrorClient.transfer(input, output, MirrorClient.MAX_BUNDLE, null);
                }
                verifyAndKeep(null);
            } catch (Exception exception) {
                fail("无法导入 APKM", exception);
            } finally {
                temporary.delete();
            }
        });
    }

    private void requestInstall() {
        if (busy || ready == null) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            setStatus("请在系统设置中允许此工具安装应用。");
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.fromParts("package", getPackageName(), null));
            try {
                startActivityForResult(settings, UNKNOWN_SOURCES);
            } catch (ActivityNotFoundException exception) {
                setStatus("系统没有提供此应用的安装权限设置。");
            }
            return;
        }
        prepareInstall();
    }

    private void prepareInstall() {
        setBusy(true);
        setStatus("正在解包并提交给系统安装器…");
        worker.execute(() -> {
            try {
                PlayBundle.Ready checked = PlayBundle.verify(this, archive, null);
                int previous = getSharedPreferences(PlayBundle.PREFS, MODE_PRIVATE)
                        .getInt(PlayBundle.SESSION_ID, -1);
                var installer = getPackageManager().getPackageInstaller();
                if (previous >= 0 && installer.getSessionInfo(previous) != null) {
                    installer.abandonSession(previous);
                }
                PlayBundle.install(this, archive, checked);
            } catch (Exception exception) {
                fail("无法启动系统安装", exception);
            }
        });
    }

    static boolean showInstallConfirmation(Intent confirmation) {
        MainActivity activity = active.get();
        if (activity == null || !activity.visible) return false;
        try {
            activity.startActivity(confirmation);
            activity.setStatus("请在 Android 安装界面确认。");
            return true;
        } catch (ActivityNotFoundException | SecurityException exception) {
            Log.w(TAG, "Could not open Android installer", exception);
            return false;
        }
    }

    static void refreshAfterInstall() {
        MainActivity activity = active.get();
        if (activity == null) return;
        PackageInfo current = activity.refreshInstalled();
        activity.clearInstalledArchive(current);
        String message = activity.reconcileInstallResult(current, false);
        activity.setBusy(false);
        if (message != null) activity.setStatus(message);
    }

    private String reconcileInstallResult(PackageInfo current, boolean showCorrection) {
        var prefs = getSharedPreferences(PlayBundle.PREFS, Context.MODE_PRIVATE);
        long requested = prefs.getLong(PlayBundle.INSTALL_VERSION, -1);
        String reported = prefs.getString(PlayBundle.INSTALL_MESSAGE, null);
        String success = PlayBundle.installSuccessMessage(prefs.getBoolean(PlayBundle.FIRST_INSTALL, false));
        if (requested < 1 && reported != null && !success.equals(reported)
                && !archive.isFile()) {
            prefs.edit().remove(PlayBundle.INSTALL_MESSAGE).apply();
            return null;
        }
        // Some system installers report cancellation after completing the installation.
        if (reported != null && !success.equals(reported)
                && current != null && requested > 0 && current.getLongVersionCode() >= requested) {
            prefs.edit().putString(PlayBundle.INSTALL_MESSAGE, success).apply();
            if (showCorrection) {
                clearInstalledArchive(current);
                setBusy(false);
                setStatus(success);
            }
            return success;
        }
        return reported;
    }

    private void clearInstalledArchive(PackageInfo current) {
        if (ready != null && current != null && current.getLongVersionCode() >= ready.versionCode()) {
            archive.delete();
            ready = null;
            updateVersion.setVisibility(View.GONE);
        }
    }

    private PackageInfo refreshInstalled() {
        String deviceAbi = PlayBundle.preferredAbi();
        installedDevice.setText("Android API " + Build.VERSION.SDK_INT + " · "
                + (deviceAbi == null ? "未知架构" : deviceAbi));
        PackageInfo info = PlayBundle.installed(this);
        if (info == null) {
            installedVersion.setText("未安装 Google Play 商店");
            checkButton.setText("检查并下载安装包");
            installButton.setText("安装 Google Play");
        } else {
            installedVersion.setText(info.versionName + "\n版本代码 " + info.getLongVersionCode());
            checkButton.setText("检查并下载更新");
            installButton.setText("安装更新");
        }
        return info;
    }

    private void showReady(PlayBundle.Ready checked) {
        ready = checked;
        showVersion(checked.versionName(), checked.versionCode(), checked.minApi());
        setBusy(false);
        setStatus("APKM 已校验，包含 " + checked.apks().size() + " 个 APK。可以安装。");
    }

    private void showVersion(String name, long code, int minApi) {
        updateVersion.setVisibility(View.VISIBLE);
        updateVersion.setText(name + "\n版本代码 " + code + " · 最低 API " + minApi);
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        checkButton.setEnabled(!busy);
        importButton.setEnabled(!busy);
        installButton.setEnabled(!busy);
        installButton.setVisibility(ready == null ? View.GONE : View.VISIBLE);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private void setStatus(String message) {
        status.setText(message);
    }

    private void finish(String message) {
        post(() -> {
            setBusy(false);
            setStatus(message);
        });
    }

    private void fail(String stage, Exception exception) {
        Log.w(TAG, stage, exception);
        String reason = exception.getLocalizedMessage();
        finish(stage + (reason == null ? "。" : "\n" + reason));
    }

    private void post(Runnable action) {
        runOnUiThread(() -> {
            if (!isDestroyed()) action.run();
        });
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout card(int color) {
        LinearLayout card = column();
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setBackground(rounded(color, 18));
        return card;
    }

    private void heading(LinearLayout card, String label) {
        TextView heading = text(label, 14, ACCENT, true);
        heading.setAccessibilityHeading(true);
        card.addView(heading);
    }

    private TextView text(String value, int size, int color, boolean strong) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(dp(2), 1);
        if (strong) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button button(String label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setMinHeight(dp(50));
        button.setMinimumHeight(dp(50));
        button.setStateListAnimator(null);
        button.setTextColor(new ColorStateList(new int[][]{
                new int[]{-android.R.attr.state_enabled}, new int[]{}
        }, new int[]{primary ? 0xffcedbd6 : 0xff79958a, primary ? Color.WHITE : ACCENT}));
        button.setBackground(new RippleDrawable(
                ColorStateList.valueOf(primary ? 0x22ffffff : 0x22006c58),
                rounded(primary ? ACCENT : 0xffebf1ee, 12), null));
        return button;
    }

    private GradientDrawable rounded(int fill, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private void add(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
