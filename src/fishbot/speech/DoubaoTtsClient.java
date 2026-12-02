package fishbot.speech;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.function.BiConsumer;

import fishbot.agent.AgentConfig;
import fishbot.monitor.MonitorClient;
import fishbot.util.JsonUtil;

/**
 * 豆包文字转语音；Agent 工具 {@code speak} 走这里。
 *
 * <ul>
 *   <li>音色以 {@code S_}/{@code icl_} 开头 → 复刻接口（openspeech unidirectional）</li>
 *   <li>其它 → SeedTTS 3.0 HTTP 流式</li>
 * </ul>
 *
 * <p>鉴权必须用语音控制台 API Key，不能用方舟 {@code ark-} Key（见 {@link SpeechAuth}）。</p>
 */
public final class DoubaoTtsClient {

    private static final String SEED_TTS3 =
            "https://voice.cn-beijing.volces.com/api/v3/text-to-speech/";
    private static final String OPENSPEECH =
            "https://openspeech.bytedance.com/api/v3/tts/unidirectional";

    private final AgentConfig config;
    private final HttpClient http;
    private final MonitorClient monitor;
    private final BiConsumer<String, String> logger;

    public DoubaoTtsClient(
            AgentConfig config,
            HttpClient http,
            MonitorClient monitor,
            BiConsumer<String, String> logger) {
        this.config = config;
        this.http = http;
        this.monitor = monitor;
        this.logger = logger;
    }

    public boolean ready() {
        return config.speechEnabled
                && SpeechAuth.ready(config)
                && config.speechVoiceId != null
                && !config.speechVoiceId.isBlank();
    }

    public byte[] synthesize(String text) throws Exception {
        if (!ready()) {
            String why = SpeechAuth.diagnose(config);
            throw new IllegalStateException(why.isBlank()
                    ? "TTS 未就绪（需语音鉴权 + speech.voiceId）"
                    : why);
        }
        String raw = text == null ? "" : text.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("空文本");
        }
        try {
            byte[] mp3 = synthesizeSmart(raw);
            if (mp3.length == 0) {
                throw new IllegalStateException("TTS 无音频数据");
            }
            report(true, raw, "(mp3 " + mp3.length + "B)");
            return mp3;
        } catch (Exception e) {
            String brief = briefError(e.getMessage());
            report(false, raw, brief);
            throw new IllegalStateException(brief, e instanceof IllegalStateException ? null : e);
        }
    }

    /** 终端 / 工具回传用短文案，避免整段 JSON 刷屏。 */
    public static String briefError(String raw) {
        String s = raw == null ? "" : raw;
        String auth = SpeechAuth.hintIfAuthError(s);
        if (!auth.isBlank()) {
            return "TTS 鉴权失败" + auth;
        }
        if (s.contains("45000030") || s.contains("not granted")) {
            return "TTS 失败：声音复刻资源未开通（控制台开通「声音复刻 2.0 字符版」，Key 与音色同项目）";
        }
        if (s.contains("45000000") || s.contains("speaker permission") || s.contains("access denied")) {
            return "TTS 失败：当前音色无权限或 Resource 与 speaker 不匹配";
        }
        // 尽量抽出 code
        int codeIdx = s.indexOf("\"code\":");
        if (codeIdx >= 0) {
            int start = codeIdx + 7;
            int end = start;
            while (end < s.length() && (Character.isDigit(s.charAt(end)) || s.charAt(end) == ' ')) {
                end++;
            }
            String code = s.substring(start, end).trim();
            if (!code.isBlank()) {
                return "TTS 失败：code=" + code;
            }
        }
        if (s.contains("TTS HTTP ")) {
            int cut = s.indexOf('{');
            return cut > 0 ? s.substring(0, cut).trim() : truncate(s, 80);
        }
        return truncate(s.isBlank() ? "TTS 失败" : s, 80);
    }

    /**
     * 路由：S_/icl_ 复刻音色只走 openspeech；预置音色走 SeedTTS 3.0。
     */
    private byte[] synthesizeSmart(String text) throws Exception {
        if (config.speechCloneVoice()) {
            byte[] mp3 = synthesizeOpenspeech(text);
            log("info", "TTS 走 openspeech｜" + config.resolvedTtsResourceId()
                    + "｜speaker=" + config.speechVoiceId);
            return mp3;
        }
        byte[] mp3 = synthesizeSeedTts3(text);
        log("info", "TTS 走 SeedTTS 3.0｜voice=" + config.speechVoiceId);
        return mp3;
    }

    private void log(String level, String msg) {
        if (logger != null) {
            logger.accept(level, msg);
        }
    }

    /** 复刻音色：openspeech HTTP Chunked。 */
    private byte[] synthesizeOpenspeech(String text) throws Exception {
        String speaker = config.speechVoiceId.trim();
        String resource = config.resolvedTtsResourceId();
        // seed-icl-2.0 必须带 model_type=4，否则服务端会落到 1.0（volc.seedicl.default）
        boolean icl2 = resource.equalsIgnoreCase("seed-icl-2.0")
                || resource.toLowerCase().contains("icl-2");
        String additions = icl2
                ? ",\"additions\":\"{\\\"model_type\\\":4}\""
                : "";
        String body = "{"
                + "\"user\":{\"uid\":\"napcat-fishbot\"},"
                + "\"req_params\":{"
                + "\"text\":\"" + JsonUtil.escape(text) + "\","
                + "\"speaker\":\"" + JsonUtil.escape(speaker) + "\","
                + "\"audio_params\":{\"format\":\"mp3\",\"sample_rate\":24000}"
                + additions
                + "}}";
        String requestId = UUID.randomUUID().toString();
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(OPENSPEECH))
                .timeout(Duration.ofSeconds(Math.max(30, config.speechTimeoutSeconds)))
                .header("Content-Type", "application/json")
                .header("X-Api-Request-Id", requestId);
        SpeechAuth.apply(b, config, resource);
        HttpRequest req = b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("TTS HTTP " + resp.statusCode() + " resource="
                    + resource + " body=" + truncate(resp.body(), 180));
        }
        return parseOpenspeechAudio(resp.body());
    }

    /** SeedTTS 3.0 预置音色。 */
    private byte[] synthesizeSeedTts3(String text) throws Exception {
        String voiceId = config.speechVoiceId.trim();
        String url = SEED_TTS3 + URLEncoder.encode(voiceId, StandardCharsets.UTF_8) + "/streaming";
        String body = "{"
                + "\"text\":\"" + JsonUtil.escape(text) + "\","
                + "\"model_id\":\"" + JsonUtil.escape(config.speechTtsModel) + "\","
                + "\"language_code\":\"zh\","
                + "\"output_format\":{\"format\":\"mp3\",\"sample_rate\":24000,\"bit_rate\":64000}"
                + "}";
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(30, config.speechTimeoutSeconds)))
                .header("Content-Type", "application/json")
                .header("X-Request-Id", UUID.randomUUID().toString());
        SpeechAuth.apply(b, config, null);
        HttpRequest req = b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("TTS HTTP " + resp.statusCode() + ": "
                    + truncate(resp.body(), 240));
        }
        return parseSeedTts3Audio(resp.body());
    }

    private static byte[] parseOpenspeechAudio(String body) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (body == null || body.isBlank()) {
            return out.toByteArray();
        }
        // 不用 JsonUtil 正则：data 里是超长 base64，会 StackOverflow
        for (String line : body.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            long code = extractJsonLong(t, "code", 0);
            String data = extractJsonString(t, "data");
            if (!data.isBlank() && !"null".equalsIgnoreCase(data)) {
                out.write(Base64.getDecoder().decode(stripWs(data)));
            }
            if (code == 20000000L) {
                break;
            }
            if (code != 0L && code != 20000000L) {
                String msg = extractJsonString(t, "message");
                throw new IllegalStateException("TTS code=" + code + " " + msg);
            }
        }
        return out.toByteArray();
    }

    private static byte[] parseSeedTts3Audio(String body) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (body == null || body.isBlank()) {
            return out.toByteArray();
        }
        for (String line : body.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            String event = extractJsonString(t, "event");
            if ("audio".equals(event)) {
                String b64 = extractJsonString(t, "audio");
                if (!b64.isBlank()) {
                    out.write(Base64.getDecoder().decode(stripWs(b64)));
                }
            } else if ("error".equals(event)) {
                String msg = extractJsonString(t, "message");
                if (msg.isBlank()) {
                    msg = truncate(t, 120);
                }
                throw new IllegalStateException("TTS 错误：" + msg);
            }
        }
        return out.toByteArray();
    }

    /** 线性扫描取 JSON 字符串字段，避免超长 base64 上正则爆栈。 */
    private static String extractJsonString(String json, String key) {
        if (json == null || key == null) {
            return "";
        }
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) {
            return "";
        }
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) {
            return "";
        }
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) {
            p++;
        }
        if (p >= json.length()) {
            return "";
        }
        if (json.regionMatches(true, p, "null", 0, 4)) {
            return "";
        }
        if (json.charAt(p) != '"') {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int j = p + 1; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '\\' && j + 1 < json.length()) {
                char n = json.charAt(++j);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'u' -> {
                        if (j + 4 < json.length()) {
                            try {
                                sb.append((char) Integer.parseInt(json.substring(j + 1, j + 5), 16));
                                j += 4;
                            } catch (NumberFormatException e) {
                                sb.append('u');
                            }
                        } else {
                            sb.append('u');
                        }
                    }
                    default -> sb.append(n);
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static long extractJsonLong(String json, String key, long defaultValue) {
        if (json == null || key == null) {
            return defaultValue;
        }
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) {
            return defaultValue;
        }
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) {
            return defaultValue;
        }
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) {
            p++;
        }
        int end = p;
        if (end < json.length() && json.charAt(end) == '-') {
            end++;
        }
        while (end < json.length() && Character.isDigit(json.charAt(end))) {
            end++;
        }
        if (end == p || (end == p + 1 && json.charAt(p) == '-')) {
            return defaultValue;
        }
        try {
            return Long.parseLong(json.substring(p, end));
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static String stripWs(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        // 音频 base64 通常无空白；有空白时再扫一遍，避免 replaceAll 正则
        if (s.indexOf(' ') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0 && s.indexOf('\t') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private void report(boolean ok, String prompt, String replyOrErr) {
        if (monitor == null) {
            return;
        }
        boolean clone = config.speechCloneVoice();
        // 复刻 2.0：汉字=1 字符；SeedTTS 3.0：汉字=2 字符（官方说明）
        long billable = clone ? billableCharsClone(prompt) : billableCharsTts3(prompt);
        String usage = "{\"usage\":{\"prompt_tokens\":" + billable
                + ",\"completion_tokens\":0,\"total_tokens\":" + billable + "}}";
        String model = clone
                ? config.resolvedTtsResourceId()
                : (config.speechTtsModel == null || config.speechTtsModel.isBlank()
                        ? "doubao-seed-tts-3.0"
                        : config.speechTtsModel);
        monitor.report(
                "doubao",
                "tts",
                model,
                prompt,
                ok ? replyOrErr : "",
                ok ? usage : String.valueOf(replyOrErr),
                billable,
                0,
                !ok);
    }

    /** 声音复刻 2.0：1 汉字 = 1 计费字符。 */
    static long billableCharsClone(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return text.codePointCount(0, text.length());
    }

    /** SeedTTS 3.0：汉字算 2，其它算 1。 */
    static long billableCharsTts3(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        long n = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                n += 2;
            } else {
                n += 1;
            }
        }
        return n;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
