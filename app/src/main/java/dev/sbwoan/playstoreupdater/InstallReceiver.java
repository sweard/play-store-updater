package dev.sbwoan.playstoreupdater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Log;

public final class InstallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!PlayBundle.INSTALL_RESULT.equals(intent.getAction())) return;
        var prefs = context.getSharedPreferences(PlayBundle.PREFS, Context.MODE_PRIVATE);
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (sessionId < 0 || sessionId != prefs.getInt(PlayBundle.SESSION_ID, -1)) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmation != null && MainActivity.showInstallConfirmation(confirmation)) return;
            Log.w("PlayStoreUpdater", "Installation confirmation could not be shown");
            prefs.edit().remove(PlayBundle.SESSION_ID)
                    .putString(PlayBundle.INSTALL_MESSAGE, "请在前台重新发起安装。").apply();
            context.getPackageManager().getPackageInstaller().abandonSession(sessionId);
            MainActivity.refreshAfterInstall();
            return;
        }
        boolean firstInstall = prefs.getBoolean(PlayBundle.FIRST_INSTALL, false);
        String detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        String message = switch (status) {
            case PackageInstaller.STATUS_SUCCESS -> PlayBundle.installSuccessMessage(firstInstall);
            case PackageInstaller.STATUS_FAILURE_ABORTED -> "已取消安装，更新包可重试。";
            default -> "系统安装器未能" + (firstInstall ? "安装" : "更新") + " Google Play（" + status + "）"
                    + (detail == null || detail.trim().isEmpty() ? "。" : "\n" + detail);
        };
        prefs.edit().remove(PlayBundle.SESSION_ID).putString(PlayBundle.INSTALL_MESSAGE, message).apply();
        MainActivity.refreshAfterInstall();
    }
}
