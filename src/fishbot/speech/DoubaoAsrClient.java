package fishbot.speech;

import java.net.URI;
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
 * 豆包录音文件识别（{@code volc.seedasr.auc}）：{@code submit} 后轮询 {@code query}。
 *
 * <p>音频 Base64 直传——QQ/NapCat 给的链接外网常拉不到，不能只丢 URL 给云端。</p>
 */
public final class DoubaoAsrClient {

    private static final String SUBMIT =
            "https://openspeech.bytedance.com/api/v3/auc/bigmodel/submit";
    private static final String QUERY =
            "https://openspeech.bytedance.com/api/v3/auc/bigmodel/query";

    private final AgentConfig config;
    private final HttpClient http;
    private final MonitorClient monitor;
    private final BiConsumer<String, String> logger;

    public DoubaoAsrClient(
            AgentConfig config,
            HttpClient http,
            MonitorClient monitor,
            BiConsumer<String, String> logger) {
        this.config = config;
        this.http = http;
        this.monitor = monitor;
        this.logger = logger;
    }

    /**
     * Base64 提交 → 轮询 {@code X-Api-Status-Code} 直到成功/失败。
     * {@code 20000000}=完成，{@code 20000001}/{@code 20000002}=处理中，其它抛错。
     */
    public String transcribe(byte[] audio, String format) throws Exception {
        if (audio == null || audio.length == 0) {
            throw new IllegalArgumentException("空音频");
        }
        String fmt = (format == null || format.isBlank()) ? "mp3" : format.trim().toLowerCase();
        String b64 = Base64.getEncoder().encodeToString(audio);
        String requestId = UUID.randomUUID().toString();
        String body = "{"
                + "\"user\":{\"uid\":\"napcat-fishbot\"},"
                + "\"audio\":{"
                + "\"data\":\"" + b64 + "\","
                + "\"format\":\"" + JsonUtil.escape(fmt) + "\""
                + "},"
                + "\"request\":{"
                + "\"model_name\":\"bigmodel\","
                + "\"enable_itn\":true,"
                + "\"enable_punc\":true"
                + "}}";

        double audioSec = estimateAudioSeconds(audio, fmt);
        String promptMeta = "(audio " + audio.length + "B ≈ " + String.format(java.util.Locale.US, "%.1fs", audioSec) + ")";

        if (!SpeechAuth.ready(config)) {
            String err = SpeechAuth.diagnose(config);
            report(false, promptMeta, err, audioSec);
            throw new IllegalStateException(err);
        }

        HttpResponse<String> submit = send(SUBMIT, requestId, body, true);
        String status = header(submit, "X-Api-Status-Code");
        String message = header(submit, "X-Api-Message");
        if (!"20000000".equals(status)) {
            String err = "ASR 提交失败：" + status + " " + message
                    + SpeechAuth.hintIfAuthError(status + " " + message);
            report(false, promptMeta, err, audioSec);
            throw new IllegalStateException(err);
        }

        long deadline = System.currentTimeMillis() + config.speechAsrTimeoutSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(800);
            HttpResponse<String> q = send(QUERY, requestId, "{}", false);
            String qStatus = header(q, "X-Api-Status-Code");
            String qMsg = header(q, "X-Api-Message");
            if ("20000000".equals(qStatus)) {
                String text = extractText(q.body());
                report(true, promptMeta, text, audioSec);
                return text == null ? "" : text.trim();
            }
            // 排队 / 处理中
            if ("20000001".equals(qStatus) || "20000002".equals(qStatus)) {
                continue;
            }
            String err = "ASR 查询失败：" + qStatus + " " + qMsg
                    + SpeechAuth.hintIfAuthError(qStatus + " " + qMsg);
            report(false, promptMeta, err, audioSec);
            throw new IllegalStateException(err);
        }
        String err = "ASR 超时（" + config.speechAsrTimeoutSeconds + "s）";
        report(false, promptMeta, err, audioSec);
        throw new IllegalStateException(err);
    }

    /**
     * 估算音频时长（秒），供监控按「0.8 元/小时」计价。
     * WAV/PCM 尽量读头；mp3 等按约 16kbps 压缩语音粗估。
     */
    static double estimateAudioSeconds(byte[] audio, String format) {
        if (audio == null || audio.length == 0) {
            return 0;
        }
        String fmt = format == null ? "" : format.toLowerCase(java.util.Locale.ROOT);
        if (fmt.contains("wav") || (audio.length >= 44
                && audio[0] == 'R' && audio[1] == 'I' && audio[2] == 'F' && audio[3] == 'F')) {
            int channels = (audio[22] & 0xff) | ((audio[23] & 0xff) << 8);
            int rate = (audio[24] & 0xff) | ((audio[25] & 0xff) << 8)
                    | ((audio[26] & 0xff) << 16) | ((audio[27] & 0xff) << 24);
            int bits = (audio[34] & 0xff) | ((audio[35] & 0xff) << 8);
            if (channels > 0 && rate > 0 && bits > 0) {
                long dataBytes = Math.max(0, audio.length - 44L);
                double bytesPerSec = rate * (bits / 8.0) * channels;
                if (bytesPerSec > 0) {
                    return dataBytes / bytesPerSec;
                }
            }
        }
        if (fmt.contains("pcm") || fmt.contains("raw") || fmt.contains("s16")) {
            // 豆包常见：16k mono s16le
            return audio.length / 2.0 / 16000.0;
        }
        // QQ get_record 多为 mp3/silk，按约 16kbps ≈ 2000 B/s
        return Math.max(0.3, audio.length / 2000.0);
    }

    private HttpResponse<String> send(String url, String requestId, String body, boolean sequence)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(30, config.speechTimeoutSeconds)))
                .header("Content-Type", "application/json")
                .header("X-Api-Request-Id", requestId);
        SpeechAuth.apply(b, config, config.speechAsrResourceId);
        if (sequence) {
            b.header("X-Api-Sequence", "-1");
        }
        HttpRequest req = b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String header(HttpResponse<?> resp, String name) {
        return resp.headers().firstValue(name).orElse("").trim();
    }

    private static String extractText(String json) {
        if (json == null || json.isBlank()) {
            return "";
        }
        String resultObj = JsonUtil.getObject(json, "result");
        if (!resultObj.isBlank()) {
            String text = JsonUtil.getString(resultObj, "text");
            if (!text.isBlank()) {
                return text;
            }
        }
        // 少数实现 result 是数组
        var arr = JsonUtil.getObjectArray(json, "result");
        if (!arr.isEmpty()) {
            String text = JsonUtil.getString(arr.get(0), "text");
            if (!text.isBlank()) {
                return text;
            }
        }
        return JsonUtil.getString(json, "text");
    }

    private void report(boolean ok, String prompt, String replyOrErr, double audioSeconds) {
        if (monitor == null) {
            return;
        }
        String usage = "{\"usage\":{\"prompt_tokens\":0,\"completion_tokens\":0,\"total_tokens\":0}}";
        // model=volc.seedasr.auc → 监控按 0.8 元/小时 × audioSeconds
        monitor.report(
                "doubao",
                "asr",
                config.speechAsrResourceId == null || config.speechAsrResourceId.isBlank()
                        ? "volc.seedasr.auc"
                        : config.speechAsrResourceId,
                prompt,
                ok ? replyOrErr : "",
                ok ? usage : String.valueOf(replyOrErr),
                0L,
                audioSeconds,
                !ok);
    }

    private void log(String level, String msg) {
        if (logger != null) {
            logger.accept(level, msg);
        }
    }
}
