package dev.zole.playstoreupdater

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.webkit.WebSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var screen by mutableStateOf(UpdaterScreenState())
    private lateinit var archive: File
    private lateinit var temporary: File
    private lateinit var mirror: MirrorClient
    private var ready: PlayBundle.Ready? = null
    private var visible = false
    private var sourceUrl = MirrorClient.LIST_URL

    private val chooseApkm = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !screen.busy) importFile(uri)
    }

    private val allowToolInstallation = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (screen.toolRelease != null && !screen.toolBusy) {
            if (packageManager.canRequestPackageInstalls()) {
                downloadTool()
            } else {
                screen = screen.copy(toolMessage = "请先允许此工具安装应用。", toolRelease = null)
            }
        }
    }

    private val allowInstallation = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (ready != null && !screen.busy) {
            if (packageManager.canRequestPackageInstalls()) {
                prepareInstall()
            } else {
                setStatus("安装权限尚未开启。APKM 已保留，可稍后重试。")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        active = WeakReference(this)
        archive = File(filesDir, "update.apkm")
        temporary = File(filesDir, "update.part")
        worker.execute {
            SelfUpdate.cleanInstalled(applicationContext)
            PlayBundle.cleanInterruptedWork(temporary, cacheDir)
        }
        mirror = MirrorClient(WebSettings.getDefaultUserAgent(this))
        val previousResult = reconcileInstallResult(refreshInstalled(), showCorrection = false)
        if (previousResult != null) setStatus(previousResult)
        if (archive.isFile) restoreArchive(previousResult)

        setContent {
            UpdaterScreen(
                state = screen,
                onCheck = ::checkForUpdate,
                onInstall = ::requestInstall,
                onImport = ::openFilePicker,
                onOpenSource = ::openSource,
                onCheckTool = ::checkTool,
                onDownloadTool = ::requestToolUpdate,
                onDismissTool = { screen = screen.copy(toolMessage = null, toolRelease = null) },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        val current = refreshInstalled()
        if (!screen.busy) reconcileInstallResult(current, showCorrection = true)
    }

    override fun onPause() {
        visible = false
        super.onPause()
    }

    override fun onDestroy() {
        if (active.get() === this) active.clear()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun checkTool() {
        if (screen.busy || screen.toolBusy) return
        screen = screen.copy(toolBusy = true, toolMessage = "正在检查 GitHub 正式版…", toolRelease = null)
        worker.execute {
            try {
                val cached = SelfUpdate.cachedTag(applicationContext)
                val release = try {
                    SelfUpdate.check()
                } catch (error: IOException) {
                    cached ?: throw error
                }
                post {
                    val reusable = release != null && release == cached
                    val result = when {
                        release == null -> "当前工具已是最新版本。"
                        reusable -> "工具 $release 的安装包已保留，是否重新安装？"
                        else -> "发现工具新版本 $release，是否下载并安装？"
                    }
                    screen = screen.copy(toolBusy = false, toolMessage = result, toolRelease = release, toolCached = reusable)
                }
            } catch (error: Exception) {
                toolError("检查工具更新失败", error)
            }
        }
    }

    private fun requestToolUpdate() {
        if (screen.busy || screen.toolBusy || screen.toolRelease == null) return
        if (packageManager.canRequestPackageInstalls()) {
            downloadTool()
            return
        }
        try {
            allowToolInstallation.launch(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null)),
            )
        } catch (error: ActivityNotFoundException) {
            toolError("无法打开安装权限设置", error)
        }
    }

    private fun downloadTool() {
        val release = screen.toolRelease ?: return
        val message = if (screen.toolCached) "正在重新校验工具 $release…" else "正在下载并校验工具 $release…"
        screen = screen.copy(toolBusy = true, toolMessage = message)
        worker.execute {
            try {
                val install = SelfUpdate.installIntent(applicationContext, release)
                post {
                    screen = screen.copy(toolBusy = false)
                    if (visible) {
                        try {
                            startActivity(install)
                            screen = screen.copy(toolMessage = null, toolRelease = null)
                        } catch (error: ActivityNotFoundException) {
                            toolError("无法打开系统安装器", error)
                        } catch (error: SecurityException) {
                            toolError("安装权限受限", error)
                        }
                    } else {
                        screen = screen.copy(toolMessage = "请在前台重新发起工具更新。")
                    }
                }
            } catch (error: Exception) {
                toolError("工具更新失败", error)
            }
        }
    }

    private fun toolError(stage: String, error: Exception) {
        post {
            screen = screen.copy(toolBusy = false, toolRelease = null, toolMessage = "$stage。\n${error.localizedMessage.orEmpty()}")
        }
    }

    private fun checkForUpdate() {
        if (screen.busy) return
        refreshInstalled()
        val deviceAbi = PlayBundle.preferredAbi()
        if (deviceAbi == null) {
            setStatus("无法读取本机 CPU 架构。")
            return
        }
        sourceUrl = MirrorClient.LIST_URL
        val cached = ready
        screen = screen.copy(busy = true, status = "正在检查 APKMirror 的最新发布版本…")
        worker.execute {
            try {
                val release = mirror.latestRelease()
                val variant = mirror.bestVariant(release, Build.VERSION.SDK_INT, deviceAbi)
                if (variant == null) {
                    finishOperation("最新发布版没有适合本机的 $deviceAbi 单架构 APKM。")
                    return@execute
                }
                post {
                    sourceUrl = variant.url.toString()
                    showVersion(variant.name, variant.versionCode, variant.minApi)
                }
                val current = PlayBundle.installed(this)
                if (current != null && variant.versionCode <= current.longVersionCode) {
                    finishOperation("本机版本已是所选版本或更高。")
                    return@execute
                }
                if (archive.isFile && cached?.versionCode == variant.versionCode) {
                    post { showReady(cached) }
                    return@execute
                }
                post {
                    setStatus(if (current == null) "正在下载 Google Play 安装包…" else "发现更新，正在下载 APKM…")
                }
                var lastRefresh = 0L
                mirror.download(variant, temporary) { bytes ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastRefresh >= 450) {
                        lastRefresh = now
                        val message = String.format(Locale.ROOT, "正在下载 APKM · %.1f MB", bytes / (1024.0 * 1024.0))
                        post { setStatus(message) }
                    }
                }
                verifyAndKeep(variant)
            } catch (exception: Exception) {
                fail("更新检查或下载失败", exception)
            } finally {
                temporary.delete()
            }
        }
    }

    private fun verifyAndKeep(variant: MirrorClient.Variant? = null) {
        post { setStatus("正在核对 APKM 版本与签名…") }
        val checked = PlayBundle.verify(this, temporary, variant)
        if (!temporary.renameTo(archive)) throw IOException("无法保存已下载的 APKM。")
        post { showReady(checked) }
    }

    private fun restoreArchive(previousMessage: String?) {
        screen = screen.copy(busy = true)
        worker.execute {
            try {
                val checked = PlayBundle.verify(this, archive)
                post {
                    showReady(checked)
                    if (previousMessage != null) setStatus(previousMessage)
                }
            } catch (_: Exception) {
                archive.delete()
                finishOperation(previousMessage ?: DEFAULT_STATUS)
            }
        }
    }

    private fun openFilePicker() {
        try {
            chooseApkm.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            setStatus("未找到可用的文件选择器。")
        }
    }

    private fun importFile(uri: Uri) {
        screen = screen.copy(busy = true, status = "正在读取所选 APKM…")
        worker.execute {
            try {
                val stream = contentResolver.openInputStream(uri)
                    ?: throw IOException("无法读取所选文件。")
                stream.use { input ->
                    temporary.outputStream().use { output ->
                        MirrorClient.transfer(input, output, MirrorClient.MAX_BUNDLE)
                    }
                }
                verifyAndKeep()
            } catch (exception: Exception) {
                fail("无法导入 APKM", exception)
            } finally {
                temporary.delete()
            }
        }
    }

    private fun openSource() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(sourceUrl)))
        } catch (_: ActivityNotFoundException) {
            setStatus("未找到可打开 APKMirror 的浏览器。")
        }
    }

    private fun requestInstall() {
        if (screen.busy || ready == null) return
        if (!packageManager.canRequestPackageInstalls()) {
            setStatus("请在系统设置中允许此工具安装应用。")
            val settings = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null),
            )
            try {
                allowInstallation.launch(settings)
            } catch (_: ActivityNotFoundException) {
                setStatus("系统没有提供此应用的安装权限设置。")
            }
            return
        }
        prepareInstall()
    }

    private fun prepareInstall() {
        screen = screen.copy(busy = true, status = "正在解包并提交给系统安装器…")
        worker.execute {
            try {
                val checked = PlayBundle.verify(this, archive)
                val previous = getSharedPreferences(PlayBundle.PREFS, MODE_PRIVATE)
                    .getInt(PlayBundle.SESSION_ID, -1)
                val installer = packageManager.packageInstaller
                if (previous >= 0 && installer.getSessionInfo(previous) != null) {
                    installer.abandonSession(previous)
                }
                PlayBundle.install(this, archive, checked)
            } catch (exception: Exception) {
                fail("无法启动系统安装", exception)
            }
        }
    }

    private fun reconcileInstallResult(current: PackageInfo?, showCorrection: Boolean): String? {
        val prefs = getSharedPreferences(PlayBundle.PREFS, MODE_PRIVATE)
        val requested = prefs.getLong(PlayBundle.INSTALL_VERSION, -1)
        val reported = prefs.getString(PlayBundle.INSTALL_MESSAGE, null) ?: return null
        val success = PlayBundle.installSuccessMessage(prefs.getBoolean(PlayBundle.FIRST_INSTALL, false))
        if (requested < 1 && reported != success && !archive.isFile) {
            prefs.edit().remove(PlayBundle.INSTALL_MESSAGE).apply()
            return null
        }
        // Some system installers report cancellation after completing the installation.
        if (reported != success && current != null && requested > 0 && current.longVersionCode >= requested) {
            prefs.edit().putString(PlayBundle.INSTALL_MESSAGE, success).apply()
            if (showCorrection) {
                clearInstalledArchive(current)
                screen = screen.copy(busy = false, status = success)
            }
            return success
        }
        return reported
    }

    private fun clearInstalledArchive(current: PackageInfo?) {
        val expected = ready ?: return
        if (current != null && current.longVersionCode >= expected.versionCode) {
            archive.delete()
            ready = null
            screen = screen.copy(candidateVersion = null, canInstall = false)
        }
    }

    private fun refreshInstalled(): PackageInfo? {
        val deviceAbi = PlayBundle.preferredAbi() ?: "未知架构"
        val api = Build.VERSION.SDK_INT
        val current = PlayBundle.installed(this)
        val version = current?.let { it.versionName + "\n版本代码 " + it.longVersionCode }
            ?: "未安装 Google Play 商店"
        screen = screen.copy(installed = current != null, installedVersion = version, device = "Android API $api · $deviceAbi")
        return current
    }

    private fun showReady(checked: PlayBundle.Ready) {
        ready = checked
        showVersion(checked.versionName, checked.versionCode, checked.minApi)
        val count = checked.apks.size
        screen = screen.copy(busy = false, canInstall = true, status = "APKM 已校验，包含 $count 个 APK。可以安装。")
    }

    private fun showVersion(name: String, code: Long, minApi: Int) {
        screen = screen.copy(candidateVersion = "$name\n版本代码 $code · 最低 API $minApi")
    }

    private fun setStatus(message: String) {
        screen = screen.copy(status = message)
    }

    private fun finishOperation(message: String) {
        post { screen = screen.copy(busy = false, status = message) }
    }

    private fun fail(stage: String, exception: Exception) {
        Log.w(TAG, stage, exception)
        val reason = exception.localizedMessage
        finishOperation(stage + if (reason == null) "。" else "\n$reason")
    }

    private fun post(action: () -> Unit) {
        runOnUiThread { if (!isDestroyed) action() }
    }

    companion object {
        private const val TAG = "PlayStoreUpdater"
        private var active = WeakReference<MainActivity>(null)

        internal fun showInstallConfirmation(confirmation: Intent): Boolean {
            val activity = active.get() ?: return false
            if (!activity.visible) return false
            return try {
                activity.startActivity(confirmation)
                activity.setStatus("请在 Android 安装界面确认。")
                true
            } catch (exception: ActivityNotFoundException) {
                Log.w(TAG, "Could not open Android installer", exception)
                false
            } catch (exception: SecurityException) {
                Log.w(TAG, "Could not open Android installer", exception)
                false
            }
        }

        internal fun refreshAfterInstall() {
            val activity = active.get() ?: return
            val current = activity.refreshInstalled()
            activity.clearInstalledArchive(current)
            val message = activity.reconcileInstallResult(current, showCorrection = false)
            activity.screen = activity.screen.copy(busy = false, status = message ?: activity.screen.status)
        }
    }
}
