package dev.zole.playstoreupdater

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

internal class MirrorClient(private val userAgent: String) {
    data class Release(val url: URI, val major: Int, val minor: Int, val patch: Int)

    data class Variant(
        val url: URI,
        val name: String,
        val versionCode: Long,
        val minApi: Int,
    )

    private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)

    fun latestRelease(): Release = latestRelease(page(URI.create(LIST_URL)))

    fun bestVariant(release: Release, deviceApi: Int, deviceAbi: String): Variant? =
        bestVariant(page(release.url, URI.create(LIST_URL)), release, deviceApi, deviceAbi)

    fun download(variant: Variant, output: File, progress: (Long) -> Unit) {
        val detail = page(variant.url, URI.create(LIST_URL))
        val downloadPath = variant.url.path + "download/"
        var next = detail.select("a[href]").firstNotNullOfOrNull { link ->
            mirrorLink(link)?.takeIf { uri ->
                uri.path == downloadPath &&
                    link.text().lowercase(Locale.ROOT).contains("download apk bundle")
            }
        } ?: throw IOException("APKMirror 未提供该变体的 APK Bundle 下载按钮。")

        var referer = variant.url
        repeat(3) {
            val connection = connect(next, referer, fileDownload = true)
            val loaded = connection.url.toURI()
            try {
                connection.inputStream.buffered().use { input ->
                    if (hasZipHeader(input)) {
                        val length = connection.contentLengthLong
                        if (length > MAX_BUNDLE) throw IOException("下载文件超出大小上限。")
                        output.outputStream().use { file ->
                            val written = transfer(input, file, MAX_BUNDLE, progress)
                            if (length >= 0 && length != written) {
                                throw IOException("下载文件不完整。")
                            }
                        }
                        return
                    }

                    next = binaryLink(parse(input, loaded))?.takeUnless { it == loaded }
                        ?: throw IOException("APKMirror 未返回文件下载地址。")
                    referer = loaded
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("APKMirror 下载跳转过多。")
    }

    private fun page(url: URI, referer: URI? = null): Document {
        val connection = connect(url, referer, fileDownload = false)
        try {
            return connection.inputStream.use { parse(it, connection.url.toURI()) }
        } finally {
            connection.disconnect()
        }
    }

    private fun connect(url: URI, referer: URI?, fileDownload: Boolean): HttpURLConnection {
        var currentUrl = url
        var currentReferer = referer
        repeat(6) {
            val mirror = isMirror(currentUrl)
            val mirrorStorage = fileDownload && isSecure(currentUrl) &&
                APKMIRROR_STORAGE.equals(currentUrl.host, ignoreCase = true)
            if (!mirror && !mirrorStorage) {
                val host = currentUrl.host
                throw IOException("APKMirror 返回了未识别的下载主机 $host。")
            }

            val connection = currentUrl.toURL().openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 25_000
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/zip,*/*;q=0.8")
            if (currentReferer != null && mirror && isMirror(currentReferer)) {
                connection.setRequestProperty("Referer", currentReferer.toString())
            }
            for ((name, values) in cookies.get(currentUrl, emptyMap())) {
                if (values.isNotEmpty()) connection.setRequestProperty(name, values.joinToString("; "))
            }

            var keep = false
            try {
                val status = connection.responseCode
                cookies.put(currentUrl, connection.headerFields)
                if (status == HttpURLConnection.HTTP_OK) {
                    keep = true
                    return connection
                }
                val location = connection.getHeaderField("Location")
                if (status !in 300..399 || location == null) {
                    throw IOException("APKMirror 返回 HTTP $status。")
                }
                currentReferer = currentUrl
                currentUrl = currentUrl.resolve(location)
            } finally {
                if (!keep) connection.disconnect()
            }
        }
        throw IOException("APKMirror 网络跳转过多。")
    }

    companion object {
        private const val DIRECTORY = "/apk/google-inc/google-play-store/"
        const val LIST_URL = "https://www.apkmirror.com" + DIRECTORY
        const val MAX_BUNDLE = 200L * 1024 * 1024

        private const val MAX_HTML = 3L * 1024 * 1024
        private const val APKMIRROR_STORAGE = "eb5e7388c3df147b74dd2379b7cf8323.r2.cloudflarestorage.com"
        private val releasePath = Regex(Regex.escape(DIRECTORY) + """google-play-store-(\d+)-(\d+)-(\d+)-release/""")
        private val androidVersion = Regex("""Android (\d+)(?:\.(\d+))?(L)?\+""", RegexOption.IGNORE_CASE)
        private val versionCodeText = Regex("""\d+""")
        private val zipHeader = byteArrayOf(0x50, 0x4b, 3, 4)
        private val releaseOrder = compareBy(Release::major, Release::minor, Release::patch)
        private val variantOrder = compareBy(Variant::minApi, Variant::versionCode)

        fun latestRelease(document: Document): Release {
            return document.select("h5.appRowTitle a[href]").mapNotNull { link ->
                if (!link.text().startsWith("Google Play Store ")) return@mapNotNull null
                val url = mirrorLink(link) ?: return@mapNotNull null
                val version = releasePath.matchEntire(url.path) ?: return@mapNotNull null
                val (major, minor, patch) = version.destructured
                Release(url, major.toInt(), minor.toInt(), patch.toInt())
            }.maxWithOrNull(releaseOrder)
                ?: throw IOException("APKMirror 页面未提供可识别的 Google Play 发布版本。")
        }

        fun bestVariant(document: Document, release: Release, deviceApi: Int, deviceAbi: String): Variant? {
            var best: Variant? = null
            var hasVariants = false
            for (row in document.select(".table-row")) {
                val cells = row.children().select(".table-cell")
                if (cells.size != 4) continue
                val variant = cells[0]
                val link = variant.selectFirst("a.accent_color[href]") ?: continue
                val url = mirrorLink(link) ?: continue
                if (!url.path.startsWith(release.url.path) || !url.path.endsWith("-android-apk-download/")) {
                    continue
                }
                hasVariants = true
                val name = link.text()
                if (deviceAbi != androidAbi(cells[1].text()) ||
                    "[0]" !in name || "BUNDLE" !in variant.select(".apkm-badge").eachText()
                ) {
                    continue
                }

                val minApi = androidApi(cells[2].text())
                if (minApi !in 0..deviceApi) continue
                val codeText = variant.selectFirst("span.colorLightBlack")?.text() ?: continue
                if (!versionCodeText.matches(codeText)) continue
                val code = codeText.toLongOrNull() ?: continue
                val candidate = Variant(url, name, code, minApi)
                if (best == null || variantOrder.compare(candidate, best) > 0) best = candidate
            }
            if (!hasVariants) throw IOException("APKMirror 发布页未返回可识别的变体表。")
            return best
        }

        fun androidAbi(mirrorAbi: String): String =
            if (mirrorAbi == "arm-v7a") "armeabi-v7a" else mirrorAbi

        fun androidApi(label: String): Int {
            val match = androidVersion.matchEntire(label) ?: return -1
            val (major, minor, large) = match.destructured
            val version = major.toInt()
            return when (version) {
                4 -> when (minor) {
                    "", "0" -> 14
                    "1" -> 16
                    "2" -> 17
                    "3" -> 18
                    "4" -> 19
                    else -> -1
                }
                5 -> if (minor == "1") 22 else 21
                6 -> 23
                7 -> if (minor == "1") 25 else 24
                8 -> if (minor == "1") 27 else 26
                in 9..11 -> version + 19
                12 -> if (large.isNotEmpty() || minor == "1") 32 else 31
                in 13..17 -> version + 20
                else -> -1
            }
        }

        private fun binaryLink(landing: Document): URI? =
            landing.select("a[href]").firstNotNullOfOrNull { link ->
                mirrorLink(link)?.takeIf { url ->
                    url.path.endsWith("/download.php") || url.path.endsWith(".apkm") ||
                        (url.path == "/download/" && url.query != null)
                }
            }

        private fun parse(input: InputStream, url: URI): Document {
            val bytes = ByteArrayOutputStream()
            transfer(input, bytes, MAX_HTML)
            return Jsoup.parse(String(bytes.toByteArray(), Charsets.UTF_8), url.toString())
        }

        private fun hasZipHeader(input: BufferedInputStream): Boolean {
            input.mark(zipHeader.size)
            val header = ByteArray(zipHeader.size)
            var offset = 0
            while (offset < header.size) {
                val read = input.read(header, offset, header.size - offset)
                if (read < 0) break
                offset += read
            }
            input.reset()
            return header.contentEquals(zipHeader)
        }

        private fun mirrorLink(link: Element): URI? {
            return try {
                URI.create(link.absUrl("href")).takeIf { isMirror(it) && it.fragment == null }
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun isMirror(uri: URI): Boolean {
            if (!isSecure(uri)) return false
            val host = uri.host.lowercase(Locale.ROOT)
            return host == "apkmirror.com" || host.endsWith(".apkmirror.com")
        }

        private fun isSecure(uri: URI): Boolean =
            uri.scheme.equals("https", ignoreCase = true) && uri.host != null &&
                uri.userInfo == null && (uri.port == -1 || uri.port == 443)

        fun transfer(
            input: InputStream,
            output: OutputStream,
            limit: Long,
            progress: ((Long) -> Unit)? = null,
        ): Long {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) return total
                total += count
                if (total > limit) throw IOException("文件超出大小上限。")
                output.write(buffer, 0, count)
                progress?.invoke(total)
            }
        }
    }
}
