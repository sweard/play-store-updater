package dev.zole.playstoreupdater

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log

class InstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val pending = goAsync()
            Thread {
                try {
                    SelfUpdate.cleanInstalled(context.applicationContext)
                } finally {
                    pending.finish()
                }
            }.start()
            return
        }
        if (intent.action != PlayBundle.INSTALL_RESULT) return
        val prefs = context.getSharedPreferences(PlayBundle.PREFS, Context.MODE_PRIVATE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (sessionId < 0 || sessionId != prefs.getInt(PlayBundle.SESSION_ID, -1)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            if (confirmation != null && MainActivity.showInstallConfirmation(confirmation)) return
            Log.w("PlayStoreUpdater", "Installation confirmation could not be shown")
            prefs.edit().remove(PlayBundle.SESSION_ID)
                .putString(PlayBundle.INSTALL_MESSAGE, "请在前台重新发起安装。").apply()
            context.packageManager.packageInstaller.abandonSession(sessionId)
            MainActivity.refreshAfterInstall()
            return
        }

        val firstInstall = prefs.getBoolean(PlayBundle.FIRST_INSTALL, false)
        val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val message = when (status) {
            PackageInstaller.STATUS_SUCCESS -> PlayBundle.installSuccessMessage(firstInstall)
            PackageInstaller.STATUS_FAILURE_ABORTED -> "已取消安装，更新包可重试。"
            else -> {
                val action = if (firstInstall) "安装" else "更新"
                val description = if (detail.isNullOrBlank()) "。" else "\n$detail"
                "系统安装器未能$action Google Play（$status）$description"
            }
        }
        prefs.edit().remove(PlayBundle.SESSION_ID).putString(PlayBundle.INSTALL_MESSAGE, message).apply()
        MainActivity.refreshAfterInstall()
    }
}
