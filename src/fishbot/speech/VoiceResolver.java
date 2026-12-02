package fishbot.speech;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.function.BiConsumer;

import fishbot.agent.AgentConfig;
import fishbot.onebot.OneBotClient;
import fishbot.util.JsonUtil;

/**
 * CQ {@code record} → ASR 可用字节。
 *
 * <p>优先 OneBot {@code get_record}（NapCat 转 mp3）；失败再试 url / 本地 path。
 * 与 {@link fishbot.media.ImageResolver} 对称：媒体引用先「落地」再给云 API。</p>
 */
public final class VoiceResolver {

    public record Audio(byte[] bytes, String format) {
    }

    private final AgentConfig config;
    private final OneBotClient oneBot;
    private final HttpClient http;
    private final BiConsumer<String, String> logger;

    public VoiceResolver(
            AgentConfig config,
            OneBotClient oneBot,
            HttpClient http,
            BiConsumer<String, String> logger) {
        this.config = config;
        this.oneBot = oneBot;
        this.http = http;
        this.logger = logger;
    }

    public Audio resolve(String ref) throws Exception {
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("空语音引用");
        }
        String r = ref.trim();
        if (r.startsWith("path:")) {
            return readLocal(r.substring("path:".length()).trim());
        }
        // Windows 绝对路径
        if (looksLikeAbsolutePath(r)) {
            return readLocal(r);
        }
        if (r.startsWith("file:")) {
            String file = r.substring("file:".length()).trim();
            if (looksLikeAbsolutePath(file)) {
                try {
                    return readLocal(file);
                } catch (Exception ignored) {
                    // fall through to get_record
                }
            }
            Audio viaApi = tryGetRecord(file);
            if (viaApi != null) {
                return viaApi;
            }
            Path local = Path.of(file);
            if (Files.isRegularFile(local)) {
                return new Audio(Files.readAllBytes(local), guessFormat(file, null));
            }
            throw new IllegalStateException("无法解析语音 file：" + shortRef(file));
        }
        if (r.startsWith("http://") || r.startsWith("https://")) {
            // QQ 多媒体链优先本机下载；get_record 对 fileid URL 常失败
            try {
                return download(r);
            } catch (Exception downloadErr) {
                String fileHint = fileNameFromUrl(r);
                if (!fileHint.isBlank()) {
                    Audio viaApi = tryGetRecord(fileHint);
                    if (viaApi != null) {
                        return viaApi;
                    }
                }
                throw downloadErr;
            }
        }
        // 裸 file id
        Audio viaApi = tryGetRecord(r);
        if (viaApi != null) {
            return viaApi;
        }
        throw new IllegalStateException("无法解析语音：" + shortRef(r));
    }

    private static Audio readLocal(String path) throws Exception {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("空本地路径");
        }
        Path local = Path.of(path);
        if (!Files.isRegularFile(local)) {
            throw new IllegalStateException("本地语音不存在：" + shortRef(path));
        }
        byte[] bytes = Files.readAllBytes(local);
        if (bytes.length == 0) {
            throw new IllegalStateException("本地语音为空：" + shortRef(path));
        }
        return new Audio(bytes, guessFormat(path, null));
    }

    private static boolean looksLikeAbsolutePath(String s) {
        if (s == null || s.isBlank()) {
            return false;
        }
        if (s.startsWith("\\\\") || s.startsWith("/")) {
            return true;
        }
        // C:\... 或 C:/...
        return s.length() >= 3
                && Character.isLetter(s.charAt(0))
                && s.charAt(1) == ':'
                && (s.charAt(2) == '\\' || s.charAt(2) == '/');
    }

    private Audio tryGetRecord(String file) {
        if (oneBot == null || file == null || file.isBlank()) {
            return null;
        }
        try {
            String params = "{\"file\":\"" + JsonUtil.escape(file)
                    + "\",\"out_format\":\"mp3\"}";
            String resp = oneBot.call("get_record", params, config.speechTimeoutSeconds * 1000L);
            long retcode = JsonUtil.getLong(resp, "retcode", -1);
            if (retcode != 0) {
                log("warn", "get_record retcode=" + retcode + " "
                        + JsonUtil.getString(resp, "message"));
                return null;
            }
            String data = JsonUtil.getObject(resp, "data");
            String source = data.isEmpty() ? resp : data;
            String b64 = JsonUtil.getString(source, "base64");
            if (!b64.isBlank()) {
                if (b64.startsWith("data:")) {
                    int comma = b64.indexOf(',');
                    b64 = comma > 0 ? b64.substring(comma + 1) : b64;
                }
                byte[] bytes = Base64.getDecoder().decode(b64.replaceAll("\\s", ""));
                if (bytes.length > 0) {
                    return new Audio(bytes, "mp3");
                }
            }
            String path = JsonUtil.getString(source, "file");
            if (!path.isBlank() && Files.isRegularFile(Path.of(path))) {
                return new Audio(Files.readAllBytes(Path.of(path)), guessFormat(path, "mp3"));
            }
            String url = JsonUtil.getString(source, "url");
            if (!url.isBlank()) {
                return download(url);
            }
        } catch (Exception e) {
            log("warn", "get_record 失败：" + e.getMessage());
        }
        return null;
    }

    private Audio download(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(10, config.speechTimeoutSeconds)))
                .GET()
                .build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("下载语音 HTTP " + resp.statusCode());
        }
        byte[] body = resp.body();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("空语音文件");
        }
        if (body.length > 20 * 1024 * 1024) {
            throw new IllegalStateException("语音过大：" + body.length);
        }
        String ct = resp.headers().firstValue("Content-Type").orElse("");
        return new Audio(body, guessFormat(url, formatFromContentType(ct)));
    }

    private static String formatFromContentType(String ct) {
        if (ct == null) {
            return "";
        }
        String c = ct.toLowerCase(Locale.ROOT);
        if (c.contains("mpeg") || c.contains("mp3")) {
            return "mp3";
        }
        if (c.contains("wav")) {
            return "wav";
        }
        if (c.contains("amr")) {
            return "amr";
        }
        if (c.contains("ogg") || c.contains("opus")) {
            return "ogg";
        }
        if (c.contains("aac") || c.contains("m4a")) {
            return "m4a";
        }
        return "";
    }

    private static String guessFormat(String name, String fallback) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.contains(".mp3") || n.endsWith("mp3")) {
            return "mp3";
        }
        if (n.contains(".wav")) {
            return "wav";
        }
        if (n.contains(".amr")) {
            return "amr";
        }
        if (n.contains(".ogg") || n.contains(".opus")) {
            return "ogg";
        }
        if (n.contains(".aac") || n.contains(".m4a")) {
            return "m4a";
        }
        if (n.contains(".silk") || n.contains("silk")) {
            // silk 需 get_record 转码；落到这里多半失败，仍标 amr 碰运气
            return "amr";
        }
        return fallback == null || fallback.isBlank() ? "mp3" : fallback;
    }

    private static String fileNameFromUrl(String url) {
        try {
            String path = URI.create(url).getPath();
            if (path == null || path.isBlank()) {
                return "";
            }
            int slash = path.lastIndexOf('/');
            return slash >= 0 ? path.substring(slash + 1) : path;
        } catch (Exception e) {
            return "";
        }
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
