package fishbot.search;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.function.BiConsumer;

import fishbot.agent.AgentConfig;
import fishbot.monitor.MonitorClient;
import fishbot.util.JsonUtil;

/**
 * 联网搜索：百炼 Qwen + {@code enable_search}（不是 DeepSeek 服务端搜索）。
 *
 * <p>由 Agent 工具 {@code web_search} 调用。多模态开搜索要流式读 SSE；
 * 优先 OpenAI 兼容网关，失败再试 DashScope multimodal。</p>
 */
public final class QwenSearchClient {

    private final AgentConfig config;
    private final HttpClient http;
    private final BiConsumer<String, String> logger;
    private final MonitorClient monitor;

    public QwenSearchClient(AgentConfig config, BiConsumer<String, String> logger) {
        this.config = config;
        this.logger = logger;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.monitor = new MonitorClient(config, http);
    }

    /** 用 Qwen 联网搜索并返回可注入工具结果的要点文本。 */
    public String search(String query, String originalQuestion) throws Exception {
        String q = query == null ? "" : query.trim();
        if (q.isBlank()) {
            return "缺少搜索词";
        }
        String key = config.searchApiKey;
        if (key == null || key.isBlank() || key.contains("在此填入")) {
            throw new IllegalStateException("未配置百炼 API Key：请在 search.apiKey 或环境变量 DASHSCOPE_API_KEY 填写");
        }
        String ask = originalQuestion != null && !originalQuestion.isBlank()
                ? originalQuestion.trim()
                : q;
        String prompt = "请联网搜索并回答（只给事实要点，带关键数字/时间/来源名；不要废话）：\n"
                + "问题：" + ask + "\n"
                + "检索词：" + q;

        try {
            StreamResult r = streamCompatible(prompt, key);
            if (!r.text.isBlank()) {
                log("info", "Qwen 联网搜索完成：" + truncate(q, 60));
                reportOk("qwen-search", prompt, r);
                return "【Qwen 联网结果】\n" + truncate(r.text.trim(), 4500);
            }
        } catch (Exception e) {
            log("warn", "Qwen 兼容接口失败，改试 multimodal：" + e.getMessage());
            monitor.report("qwen", "qwen-search", config.searchModel, prompt, "", String.valueOf(e), true);
        }
        StreamResult r = streamMultimodal(prompt, key);
        if (r.text.isBlank()) {
            monitor.report("qwen", "qwen-search", config.searchModel, prompt, "", "empty result", true);
            return "Qwen 联网搜索无有效结果：" + q;
        }
        log("info", "Qwen 联网搜索完成(multimodal)：" + truncate(q, 60));
        reportOk("qwen-search-mm", prompt, r);
        return "【Qwen 联网结果】\n" + truncate(r.text.trim(), 4500);
    }

    private void reportOk(String kind, String prompt, StreamResult r) {
        String usageBody = r.usageJson.isBlank() ? "{}" : "{\"usage\":" + r.usageJson + "}";
        monitor.report("qwen", kind, config.searchModel, prompt, r.text, usageBody, false);
    }

    /** OpenAI 兼容 Chat Completions + SSE + enable_search。 */
    private StreamResult streamCompatible(String prompt, String apiKey) throws Exception {
        String base = trimSlash(config.searchBaseUrl);
        String strategy = config.searchStrategy == null || config.searchStrategy.isBlank()
                ? "turbo"
                : config.searchStrategy;
        String body = "{"
                + "\"model\":\"" + JsonUtil.escape(config.searchModel) + "\","
                + "\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"" + JsonUtil.escape(prompt) + "\"}"
                + "]}],"
                + "\"stream\":true,"
                + "\"stream_options\":{\"include_usage\":true},"
                + "\"enable_search\":true,"
                + "\"search_options\":{\"search_strategy\":\"" + JsonUtil.escape(strategy)
                + "\",\"enable_source\":true}"
                + "}";
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(base + "/chat/completions"))
                .timeout(Duration.ofSeconds(Math.max(30, config.searchTimeoutSeconds)))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> resp = sendStreamWithIdleRetry(request);
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + truncate(err, 300));
        }
        return readOpenAiSse(resp.body());
    }

    /** DashScope multimodal-generation 流式。 */
    private StreamResult streamMultimodal(String prompt, String apiKey) throws Exception {
        String strategy = config.searchStrategy == null || config.searchStrategy.isBlank()
                ? "turbo"
                : config.searchStrategy;
        String body = "{"
                + "\"model\":\"" + JsonUtil.escape(config.searchModel) + "\","
                + "\"input\":{\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"text\":\"" + JsonUtil.escape(prompt) + "\"}"
                + "]}]},"
                + "\"parameters\":{"
                + "\"enable_search\":true,"
                + "\"search_options\":{\"search_strategy\":\"" + JsonUtil.escape(strategy) + "\",\"enable_source\":true},"
                + "\"incremental_output\":true"
                + "}}";
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation"))
                .timeout(Duration.ofSeconds(Math.max(30, config.searchTimeoutSeconds)))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("X-DashScope-SSE", "enable")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> resp = sendStreamWithIdleRetry(request);
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new IllegalStateException("multimodal HTTP " + resp.statusCode() + ": " + truncate(err, 300));
        }
        return readDashScopeSse(resp.body());
    }

    private HttpResponse<InputStream> sendStreamWithIdleRetry(HttpRequest request) throws Exception {
        final int maxAttempts = 3;
        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException e) {
                last = e;
                if (attempt >= maxAttempts || !isTransientDisconnect(e)) {
                    throw e;
                }
                log("warn", "Qwen 连接中断，自动重试 " + attempt + "/" + (maxAttempts - 1)
                        + "：" + e.getMessage());
                try {
                    Thread.sleep(150L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last != null ? last : new IOException("Qwen 请求失败");
    }

    private static boolean isTransientDisconnect(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String msg = t.getMessage() == null ? "" : t.getMessage().toLowerCase(Locale.ROOT);
            if (t instanceof java.net.SocketException
                    || t.getClass().getName().contains("ClosedChannel")
                    || msg.contains("connection reset")
                    || msg.contains("broken pipe")
                    || msg.contains("connection abort")) {
                return true;
            }
        }
        return false;
    }

    private static StreamResult readOpenAiSse(java.io.InputStream in) throws Exception {
        StringBuilder out = new StringBuilder();
        String usageJson = "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) {
                    continue;
                }
                String usage = JsonUtil.getObject(data, "usage");
                if (!usage.isBlank()) {
                    usageJson = usage;
                }
                java.util.List<String> choices = JsonUtil.getObjectArray(data, "choices");
                if (!choices.isEmpty()) {
                    String d = JsonUtil.getObject(choices.get(0), "delta");
                    String c = JsonUtil.getString(d, "content");
                    if (c.isBlank()) {
                        String msg = JsonUtil.getObject(choices.get(0), "message");
                        c = JsonUtil.getString(msg, "content");
                    }
                    if (c.isBlank() && !d.isBlank()) {
                        c = extractTextPieces(d);
                    }
                    out.append(c);
                }
            }
        }
        return new StreamResult(out.toString(), usageJson);
    }

    private static StreamResult readDashScopeSse(java.io.InputStream in) throws Exception {
        StringBuilder out = new StringBuilder();
        String usageJson = "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty()) {
                    continue;
                }
                String usage = JsonUtil.getObject(data, "usage");
                if (!usage.isBlank()) {
                    usageJson = usage;
                }
                String output = JsonUtil.getObject(data, "output");
                if (output.isBlank()) {
                    continue;
                }
                java.util.List<String> choices = JsonUtil.getObjectArray(output, "choices");
                if (!choices.isEmpty()) {
                    String message = JsonUtil.getObject(choices.get(0), "message");
                    String c = JsonUtil.getString(message, "content");
                    if (c.isBlank()) {
                        c = extractTextPieces(message);
                    }
                    out.append(c);
                } else {
                    String text = JsonUtil.getString(output, "text");
                    if (!text.isBlank()) {
                        out.append(text);
                    }
                }
            }
        }
        return new StreamResult(out.toString(), usageJson);
    }

    private record StreamResult(String text, String usageJson) {
    }

    /** 从含 "text":"..." 的片段里拼接文本（兼容 content 数组）。 */
    private static String extractTextPieces(String json) {
        if (json == null || json.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(json);
        while (m.find()) {
            sb.append(JsonUtil.unescape(m.group(1)));
        }
        if (sb.length() == 0) {
            String c = JsonUtil.getString(json, "content");
            if (!c.isBlank()) {
                return c;
            }
        }
        return sb.toString();
    }

    private static String trimSlash(String base) {
        if (base == null || base.isBlank()) {
            return "https://dashscope.aliyuncs.com/compatible-mode/v1";
        }
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private void log(String level, String msg) {
        if (logger != null) {
            logger.accept(level, msg);
        }
    }
}
