package dev.zole.playstoreupdater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

class UpdateFileProvider : FileProvider()

internal object SelfUpdate {
    private const val RELEASES = "https://github.com/sweard/play-store-updater/releases"
    private const val MAX_APK = 32L * 1024 * 1024
    private val versionPattern = Regex("""v([0-9]+)\.([0-9]+)\.([0-9]+)""")
    private val hosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    fun check(): String? {
        // GitHub redirects /latest to the stable tag without using the REST API quota.
        val connection = connect(URL("$RELEASES/latest"))
        try {
            val code = connection.responseCode
            if (code !in 300..399) throw IOException("GitHub 未返回正式版地址（HTTP $code）。")
            val location = connection.getHeaderField("Location") ?: throw IOException("缺少发布地址。")
            return newerTag(location, BuildConfig.VERSION_NAME)
        } finally {
            connection.disconnect()
        }
    }

    internal fun newerTag(location: String, current: String): String? {
        val prefix = "$RELEASES/tag/"
        if (!location.startsWith(prefix)) throw IOException("发布地址与工具仓库不匹配。")
        val tag = location.removePrefix(prefix)
        fun version(value: String): List<Int> {
            val match = versionPattern.matchEntire(value) ?: throw IOException("无法识别版本号。")
            return match.groupValues.drop(1).map { it.toInt() }
        }
        val latest = version(tag)
        val installed = version("v$current")
        val difference = latest.indices.firstOrNull { latest[it] != installed[it] } ?: return null
        return tag.takeIf { latest[difference] > installed[difference] }
    }

    private fun connect(url: URL): HttpURLConnection {
        if (url.protocol != "https" || url.host !in hosts) throw IOException("下载地址无效。")
        return (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 25_000
            setRequestProperty("User-Agent", "PlayStoreUpdater/" + BuildConfig.VERSION_NAME)
        }
    }

    private fun fetch(address: String, consume: (InputStream) -> Unit) {
        var url = URL(address)
        repeat(5) {
            val connection = connect(url)
            try {
                when (val code = connection.responseCode) {
                    200 -> return connection.inputStream.use(consume)
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: throw IOException("下载地址缺失。")
                        url = URL(url, location)
                    }
                    404 -> throw IOException("发布文件暂不可用，请稍后再试。")
                    else -> throw IOException("GitHub 返回 HTTP $code。")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("下载跳转次数过多。")
    }

    private val cachedName = Regex("""tool-(v[0-9]+\.[0-9]+\.[0-9]+)-([0-9a-f]{64})\.apk""")

    private fun directory(context: Context) = File(context.cacheDir, "self-update")

    fun cleanInstalled(context: Context) {
        val files = directory(context).listFiles() ?: return
        val pm = context.packageManager
        val installed = pm.getPackageInfo(context.packageName, 0).longVersionCode
        for (file in files) {
            if (!file.name.startsWith("tool-") || file.extension != "apk") continue
            // Older releases used random names. Compare the actual package version.
            val archive = pm.getPackageArchiveInfo(file.path, 0) ?: continue
            if (archive.packageName == context.packageName && archive.longVersionCode <= installed) {
                file.delete()
            }
        }
    }

    fun cachedTag(context: Context): String? = directory(context).listFiles()?.firstNotNullOfOrNull {
        cachedName.matchEntire(it.name)?.groupValues?.get(1)
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

    private fun cachedApk(context: Context, tag: String): File? {
        for (file in directory(context).listFiles().orEmpty()) {
            val match = cachedName.matchEntire(file.name) ?: continue
            if (match.groupValues[1] != tag) continue
            try {
                if (file.length() !in 1..MAX_APK) throw IOException("缓存大小无效。")
                val digest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(file.inputStream(), digest).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (input.read(buffer) != -1) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    }
                }
                if (digest.hex() != match.groupValues[2]) throw IOException("缓存校验失败。")
                verify(context, file, tag)
                return file
            } catch (_: IOException) {
                file.delete()
            }
        }
        return null
    }

    fun installIntent(context: Context, tag: String): Intent {
        val file = cachedApk(context, tag) ?: download(context, tag)
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun download(context: Context, tag: String): File {
        val url = "$RELEASES/download/$tag/PlayStoreUpdater-$tag.apk"
        val checksum = ByteArrayOutputStream()
        fetch("$url.sha256") { input -> MirrorClient.transfer(input, checksum, 256L) }
        val expected = checksum.toString("US-ASCII").trim()
        if (!expected.matches(Regex("[0-9a-f]{64}"))) throw IOException("发布包校验值无效。")
        val directory = directory(context)
        directory.mkdirs()
        val file = File.createTempFile("tool-", ".part", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            fetch(url) { input ->
                DigestOutputStream(file.outputStream(), digest).use { output ->
                    MirrorClient.transfer(input, output, MAX_APK)
                }
            }
            if (digest.hex() != expected) throw IOException("APK 文件校验失败。")
            verify(context, file, tag)
            val ready = File(directory, "tool-$tag-$expected.apk")
            if (!file.renameTo(ready)) throw IOException("无法保存工具更新包。")
            directory.listFiles()?.filter { it != ready && it.name.startsWith("tool-") && it.extension == "apk" }
                ?.forEach { it.delete() }
            return ready
        } finally {
            file.delete()
        }
    }

    internal fun verify(context: Context, file: File, tag: String) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val current = pm.getPackageInfo(context.packageName, flags)
        // Android 10 only collects archive certificates when GET_SIGNATURES is also set.
        @Suppress("DEPRECATION")
        val archiveFlags = flags or PackageManager.GET_SIGNATURES
        val apk = pm.getPackageArchiveInfo(file.path, archiveFlags) ?: throw IOException("无法解析更新包。")
        if (apk.packageName != context.packageName || "v${apk.versionName}" != tag ||
            apk.longVersionCode <= current.longVersionCode || (apk.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) > Build.VERSION.SDK_INT
        ) throw IOException("更新包与本机应用或系统版本不匹配。")
        val signers = current.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        if (signers.isEmpty() || apk.signingInfo?.apkContentsSigners?.toSet() != signers) {
            throw IOException("工具签名不一致，无法覆盖安装。")
        }
    }
}
