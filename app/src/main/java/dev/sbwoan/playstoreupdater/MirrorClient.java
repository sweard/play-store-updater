package dev.sbwoan.playstoreupdater;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MirrorClient {
    static final String DIRECTORY = "/apk/google-inc/google-play-store/";
    static final String LIST_URL = "https://www.apkmirror.com" + DIRECTORY;
    static final long MAX_BUNDLE = 200L * 1024 * 1024;

    private static final Pattern RELEASE = Pattern.compile(
            Pattern.quote(DIRECTORY) + "google-play-store-(\\d+)-(\\d+)-(\\d+)-release/");
    private static final Pattern ANDROID = Pattern.compile(
            "^Android (\\d+)(?:\\.(\\d+))?(L)?\\+$", Pattern.CASE_INSENSITIVE);
    private static final int MAX_HTML = 3 * 1024 * 1024;
    private static final String APKMIRROR_STORAGE = "eb5e7388c3df147b74dd2379b7cf8323.r2.cloudflarestorage.com";

    record Release(URI url, int major, int minor, int patch) { }
    record Variant(URI url, String name, long versionCode, int minApi, String androidLabel) { }

    private static final Comparator<Release> RELEASE_ORDER =
            Comparator.comparingInt(Release::major)
                    .thenComparingInt(Release::minor).thenComparingInt(Release::patch);
    private static final Comparator<Variant> VARIANT_ORDER =
            Comparator.comparingInt(Variant::minApi).thenComparingLong(Variant::versionCode);

    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
    private final String userAgent;

    MirrorClient(String userAgent) {
        this.userAgent = userAgent;
    }

    Release latestRelease() throws IOException {
        return latestRelease(page(URI.create(LIST_URL), null));
    }

    Variant bestVariant(Release release, int deviceApi, String deviceAbi) throws IOException {
        Document document = page(release.url(), URI.create(LIST_URL));
        return bestVariant(document, release, deviceApi, deviceAbi);
    }

    static Release latestRelease(Document document) throws IOException {
        Release best = null;
        for (Element link : document.select("h5.appRowTitle a[href]")) {
            URI url = mirrorLink(link);
            if (url == null || !link.text().startsWith("Google Play Store ")) continue;
            Matcher version = RELEASE.matcher(url.getPath());
            if (!version.matches()) continue;
            Release candidate = new Release(url, Integer.parseInt(version.group(1)),
                    Integer.parseInt(version.group(2)), Integer.parseInt(version.group(3)));
            if (best == null || RELEASE_ORDER.compare(candidate, best) > 0) best = candidate;
        }
        if (best == null) throw new IOException("APKMirror 页面未提供可识别的 Google Play 发布版本。");
        return best;
    }

    static Variant bestVariant(Document document, Release release, int deviceApi, String deviceAbi)
            throws IOException {
        Variant best = null;
        boolean hasVariants = false;
        for (Element row : document.select(".table-row")) {
            Elements cells = row.children().select(".table-cell");
            if (cells.size() != 4) continue;
            Element variant = cells.get(0);
            Element link = variant.selectFirst("a.accent_color[href]");
            URI url = link == null ? null : mirrorLink(link);
            if (url == null || !url.getPath().startsWith(release.url().getPath())
                    || !url.getPath().endsWith("-android-apk-download/")) continue;
            hasVariants = true;
            if (!deviceAbi.equals(androidAbi(cells.get(1).text()))
                    || !link.text().contains("[0]")
                    || !variant.select(".apkm-badge").eachText().contains("BUNDLE")) continue;

            String androidLabel = cells.get(2).text();
            int minApi = androidApi(androidLabel);
            Element code = variant.selectFirst("span.colorLightBlack");
            if (minApi < 0 || minApi > deviceApi || code == null || !code.text().matches("\\d+")) {
                continue;
            }
            Variant candidate = new Variant(url, link.text(), Long.parseLong(code.text()),
                    minApi, androidLabel);
            if (best == null || VARIANT_ORDER.compare(candidate, best) > 0) best = candidate;
        }
        if (!hasVariants) throw new IOException("APKMirror 发布页未返回可识别的变体表。");
        return best;
    }

    static String androidAbi(String mirrorAbi) {
        return "arm-v7a".equals(mirrorAbi) ? "armeabi-v7a" : mirrorAbi;
    }

    static int androidApi(String label) {
        Matcher m = ANDROID.matcher(label);
        if (!m.matches()) return -1;
        int version = Integer.parseInt(m.group(1));
        String minor = m.group(2);
        if (version == 12 && (m.group(3) != null || "1".equals(minor))) return 32;
        return switch (version) {
            case 4 -> minor == null || "0".equals(minor) ? 14
                    : switch (minor) { case "1" -> 16; case "2" -> 17; case "3" -> 18; case "4" -> 19; default -> -1; };
            case 5 -> "1".equals(minor) ? 22 : 21;
            case 6 -> 23;
            case 7 -> "1".equals(minor) ? 25 : 24;
            case 8 -> "1".equals(minor) ? 27 : 26;
            case 9, 10, 11, 12 -> version + 19;
            case 13, 14, 15, 16, 17 -> version + 20;
            default -> -1;
        };
    }

    void download(Variant variant, File output, LongConsumer progress) throws IOException {
        Document detail = page(variant.url(), URI.create(LIST_URL));
        URI next = null;
        for (Element link : detail.select("a[href]")) {
            URI url = mirrorLink(link);
            if (url != null && url.getPath().equals(variant.url().getPath() + "download/")
                    && link.text().toLowerCase(Locale.ROOT).contains("download apk bundle")) {
                next = url;
                break;
            }
        }
        if (next == null) throw new IOException("APKMirror 未提供该变体的 APK Bundle 下载按钮。");

        URI referer = variant.url();
        for (int step = 0; step < 3; step++) {
            HttpURLConnection connection = connect(next, referer, true);
            URI loaded = URI.create(connection.getURL().toString());
            try (BufferedInputStream input = new BufferedInputStream(connection.getInputStream())) {
                input.mark(4);
                byte[] magic = new byte[4];
                int headerLength = 0;
                while (headerLength < magic.length) {
                    int count = input.read(magic, headerLength, magic.length - headerLength);
                    if (count < 0) break;
                    headerLength += count;
                }
                input.reset();
                if (headerLength == 4 && magic[0] == 'P' && magic[1] == 'K'
                        && magic[2] == 3 && magic[3] == 4) {
                    long length = connection.getContentLengthLong();
                    if (length > MAX_BUNDLE) throw new IOException("下载文件超出大小上限。");
                    try (FileOutputStream file = new FileOutputStream(output)) {
                        long written = transfer(input, file, MAX_BUNDLE, progress);
                        if (length >= 0 && length != written) throw new IOException("下载文件不完整。");
                    }
                    return;
                }
                Document landing = parse(input, loaded);
                next = binaryLink(landing);
                if (next == null || next.equals(loaded)) {
                    throw new IOException("APKMirror 未返回文件下载地址。");
                }
                referer = loaded;
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("APKMirror 下载跳转过多。");
    }

    static URI binaryLink(Document landing) {
        for (Element link : landing.select("a[href]")) {
            URI url = mirrorLink(link);
            if (url == null) continue;
            String path = url.getPath();
            if (path.endsWith("/download.php") || path.endsWith(".apkm")
                    || (path.equals("/download/") && url.getQuery() != null)) return url;
        }
        return null;
    }

    private Document page(URI url, URI referer) throws IOException {
        HttpURLConnection connection = connect(url, referer, false);
        try (InputStream input = connection.getInputStream()) {
            return parse(input, URI.create(connection.getURL().toString()));
        } finally {
            connection.disconnect();
        }
    }

    private static Document parse(InputStream input, URI url) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        transfer(input, bytes, MAX_HTML, null);
        return Jsoup.parse(new String(bytes.toByteArray(), StandardCharsets.UTF_8), url.toString());
    }

    private HttpURLConnection connect(URI url, URI referer, boolean fileDownload) throws IOException {
        for (int redirect = 0; redirect < 6; redirect++) {
            boolean mirror = isMirror(url);
            boolean mirrorStorage = fileDownload && isSecure(url) && APKMIRROR_STORAGE.equalsIgnoreCase(url.getHost());
            if (!mirror && !mirrorStorage) {
                throw new IOException("APKMirror 返回了未识别的下载主机 " + url.getHost() + "。");
            }
            HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(25_000);
            connection.setRequestProperty("User-Agent", userAgent);
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/zip,*/*;q=0.8");
            if (referer != null && mirror && isMirror(referer)) {
                connection.setRequestProperty("Referer", referer.toString());
            }
            for (Map.Entry<String, java.util.List<String>> header : cookies.get(url, java.util.Collections.emptyMap()).entrySet()) {
                if (!header.getValue().isEmpty()) {
                    connection.setRequestProperty(header.getKey(), String.join("; ", header.getValue()));
                }
            }
            boolean keep = false;
            try {
                int status = connection.getResponseCode();
                cookies.put(url, connection.getHeaderFields());
                if (status == 200) {
                    keep = true;
                    return connection;
                }
                String location = connection.getHeaderField("Location");
                if (status >= 300 && status < 400 && location != null) {
                    referer = url;
                    url = url.resolve(location);
                } else {
                    throw new IOException("APKMirror 返回 HTTP " + status + "。");
                }
            } finally {
                if (!keep) connection.disconnect();
            }
        }
        throw new IOException("APKMirror 网络跳转过多。");
    }

    private static URI mirrorLink(Element link) {
        try {
            URI uri = URI.create(link.absUrl("href"));
            return isMirror(uri) && uri.getFragment() == null ? uri : null;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static boolean isMirror(URI uri) {
        if (!isSecure(uri)) return false;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.equals("apkmirror.com") || host.endsWith(".apkmirror.com");
    }

    private static boolean isSecure(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    static long transfer(InputStream input, java.io.OutputStream output, long limit,
                         LongConsumer progress) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            total += count;
            if (total > limit) throw new IOException("文件超出大小上限。");
            output.write(buffer, 0, count);
            if (progress != null) progress.accept(total);
        }
        return total;
    }
}
