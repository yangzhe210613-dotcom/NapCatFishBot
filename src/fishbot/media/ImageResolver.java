package fishbot.media;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

import fishbot.agent.AgentConfig;
import fishbot.onebot.OneBotClient;
import fishbot.util.JsonUtil;

/**
 * CQ 图片引用 → DeepSeek {@code image_url}（https 或 {@code data:}）。
 *
 * <p>坑：QQ 多媒体链带 rkey，云端 DeepSeek 拉不到（Connection reset）；
 * NapCat 本机文件服务同理。这类 URL 一律本机下载转 data URI。</p>
 *
 * @see MediaParser 先抽出 ref，再交给本类
 */
public final class ImageResolver {

    private final AgentConfig config;
    private final OneBotClient oneBot;
    private final HttpClient http;
    private final BiConsumer<String, String> logger;

    public ImageResolver(AgentConfig config, OneBotClient oneBot, BiConsumer<String, String> logger) {
        this.config = config;
        this.oneBot = oneBot;
        this.logger = logger;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /** 批量解析，受 {@code vision.maxImages} 限制；单张失败只记日志不拖垮整轮。 */
    public List<String> resolveForVision(List<String> refs) {
        if (refs == null || refs.isEmpty() || !config.visionEnabled) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        int limit = Math.max(1, config.visionMaxImages);
        for (String ref : refs) {
            if (out.size() >= limit) {
                break;
            }
            try {
                String ready = resolveOne(ref);
                if (ready != null && !ready.isBlank()) {
                    out.add(ready);
                }
            } catch (Exception e) {
                log("warn", "图片解析失败：" + shortRef(ref) + " → " + e);
            }
        }
        return out;
    }

    private String resolveOne(String ref) throws Exception {
        if (ref.startsWith("http://") || ref.startsWith("https://")) {
            // DeepSeek 只能拉真正的公网图；QQ 多媒体链（带 rkey）云端拉不到，会 Connection reset
            // 本机 NapCat 文件服务同理 → 一律本机下载转 data: URL
            if (needsLocalFetch(ref)) {
                return downloadAsDataUrl(ref);
            }
            return ref;
        }
        if (ref.startsWith("file:")) {
            String file = ref.substring("file:".length()).trim();
            if (file.isEmpty()) {
                return null;
            }
            Path local = Path.of(file);
            if (Files.isRegularFile(local)) {
                return fileToDataUrl(local);
            }
            return fetchViaGetImage(file);
        }
        if (Files.isRegularFile(Path.of(ref))) {
            return fileToDataUrl(Path.of(ref));
        }
        return null;
    }

    private String fetchViaGetImage(String file) throws Exception {
        if (oneBot == null) {
            return null;
        }
        String params = "{\"file\":\"" + JsonUtil.escape(file) + "\"}";
        String resp = oneBot.call("get_image", params, config.visionDownloadTimeoutSeconds * 1000L);
        long retcode = JsonUtil.getLong(resp, "retcode", -1);
        if (retcode != 0) {
            throw new IllegalStateException("get_image retcode=" + retcode + " "
                    + JsonUtil.getString(resp, "message"));
        }
        String data = JsonUtil.getObject(resp, "data");
        String source = data.isEmpty() ? resp : data;
        String base64 = JsonUtil.getString(source, "base64");
        if (!base64.isBlank()) {
            String mime = guessMimeFromBase64OrName(base64, file);
            // 有的实现已带 data: 前缀
            if (base64.startsWith("data:")) {
                return base64;
            }
            return "data:" + mime + ";base64," + base64.replaceAll("\\s", "");
        }
        String url = JsonUtil.getString(source, "url");
        if (!url.isBlank()) {
            if (needsLocalFetch(url)) {
                return downloadAsDataUrl(url);
            }
            return url;
        }
        String path = JsonUtil.getString(source, "file");
        if (!path.isBlank() && Files.isRegularFile(Path.of(path))) {
            return fileToDataUrl(Path.of(path));
        }
        return null;
    }

    private String downloadAsDataUrl(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(config.visionDownloadTimeoutSeconds))
                .GET()
                .build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + resp.statusCode());
        }
        byte[] body = resp.body();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("空图片");
        }
        // 简单大小保护：过大就拒，避免撑爆请求体
        if (body.length > 12 * 1024 * 1024) {
            throw new IllegalStateException("图片过大：" + body.length);
        }
        String mime = contentType(resp.headers().firstValue("Content-Type").orElse(""), body, url);
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(body);
    }

    private static String fileToDataUrl(Path path) throws Exception {
        byte[] body = Files.readAllBytes(path);
        if (body.length > 12 * 1024 * 1024) {
            throw new IllegalStateException("图片过大：" + body.length);
        }
        String mime = guessMimeFromBytes(body, path.getFileName().toString());
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(body);
    }

    private static boolean isLocalUrl(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains("://127.0.0.1") || u.contains("://localhost") || u.contains("://0.0.0.0");
    }

    /** 本机地址、QQ/腾讯图床、过长 URL：DeepSeek 侧拉不了，需先转 base64。 */
    private static boolean needsLocalFetch(String url) {
        if (url == null || url.isBlank()) {
            return true;
        }
        if (isLocalUrl(url) || url.length() > 8000) {
            return true;
        }
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains("qq.com")
                || u.contains("qpic.cn")
                || u.contains("gtimg.cn")
                || u.contains("myqcloud.com")
                || u.contains("tencent.com");
    }

    private static String contentType(String header, byte[] body, String url) {
        if (header != null) {
            String h = header.toLowerCase(Locale.ROOT);
            if (h.startsWith("image/")) {
                int semi = h.indexOf(';');
                return semi > 0 ? h.substring(0, semi).trim() : h.trim();
            }
        }
        return guessMimeFromBytes(body, url);
    }

    private static String guessMimeFromBase64OrName(String base64, String name) {
        if (base64.startsWith("/9j/")) {
            return "image/jpeg";
        }
        if (base64.startsWith("iVBOR")) {
            return "image/png";
        }
        if (base64.startsWith("R0lG")) {
            return "image/gif";
        }
        if (base64.startsWith("UklG")) {
            return "image/webp";
        }
        return guessMimeFromBytes(new byte[0], name);
    }

    private static String guessMimeFromBytes(byte[] body, String name) {
        if (body != null && body.length >= 3) {
            if (body[0] == (byte) 0xFF && body[1] == (byte) 0xD8) {
                return "image/jpeg";
            }
            if (body[0] == (byte) 0x89 && body[1] == 'P' && body[2] == 'N') {
                return "image/png";
            }
            if (body[0] == 'G' && body[1] == 'I' && body[2] == 'F') {
                return "image/gif";
            }
            if (body.length >= 12 && body[0] == 'R' && body[1] == 'I' && body[2] == 'F' && body[3] == 'F') {
                return "image/webp";
            }
        }
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".png")) {
            return "image/png";
        }
        if (n.endsWith(".gif")) {
            return "image/gif";
        }
        if (n.endsWith(".webp")) {
            return "image/webp";
        }
        return "image/jpeg";
    }

    private static String shortRef(String ref) {
        if (ref == null) {
            return "";
        }
        return ref.length() <= 60 ? ref : ref.substring(0, 60) + "…";
    }

    private void log(String level, String message) {
        if (logger != null) {
            logger.accept(level, message);
        }
    }
}
