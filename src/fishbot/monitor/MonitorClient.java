package fishbot.monitor;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import fishbot.agent.AgentConfig;
import fishbot.util.JsonUtil;

/**
 * 把每次 API 调用异步 POST 到本地 ApiMonitor 网页。
 *
 * <p>{@code monitor.enabled=false} 时 {@link #report} 直接 return。
 * 连不上只节流打警告，绝不拖慢主对话。</p>
 *
 * <p>豆包语音可附带 {@code billableChars} / {@code audioSeconds}，供监控按官方后付费价估算。</p>
 */
public final class MonitorClient {

    /** 连不上时多久只打一条警告（毫秒）。 */
    private static final long WARN_COOLDOWN_MS = 60_000L;

    private final AgentConfig config;
    private final HttpClient http;
    private final ExecutorService workers = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "api-monitor");
        t.setDaemon(true);
        return t;
    });
    private final AtomicLong lastWarnAt = new AtomicLong(0);
    private final AtomicLong suppressed = new AtomicLong(0);

    public MonitorClient(AgentConfig config, HttpClient http) {
        this.config = config;
        this.http = http;
    }

    public void report(
            String provider,
            String kind,
            String model,
            String promptPreview,
            String replyPreview,
            String usageJsonOrBody,
            boolean error) {
        report(provider, kind, model, promptPreview, replyPreview, usageJsonOrBody, 0, 0, error);
    }

    /**
     * @param billableChars 豆包 TTS/复刻/端到端文本侧计费字符（或近似 token）
     * @param audioSeconds  豆包 ASR 输入时长，或 S2S 输出音频时长（秒）
     */
    public void report(
            String provider,
            String kind,
            String model,
            String promptPreview,
            String replyPreview,
            String usageJsonOrBody,
            long billableChars,
            double audioSeconds,
            boolean error) {
        if (!config.monitorEnabled || config.monitorUrl == null || config.monitorUrl.isBlank()) {
            return;
        }
        workers.execute(() -> {
            try {
                String body = usageJsonOrBody == null ? "" : usageJsonOrBody;
                String usage = JsonUtil.getObject(body, "usage");
                if (usage.isBlank()) {
                    usage = body; // 已是 usage 对象时直接读字段
                }
                long prompt = JsonUtil.getLong(usage, "prompt_tokens", 0);
                if (prompt <= 0) {
                    prompt = JsonUtil.getLong(usage, "input_tokens", 0);
                }
                long completion = JsonUtil.getLong(usage, "completion_tokens", 0);
                if (completion <= 0) {
                    completion = JsonUtil.getLong(usage, "output_tokens", 0);
                }
                long total = JsonUtil.getLong(usage, "total_tokens", prompt + completion);
                long hit = JsonUtil.getLong(usage, "prompt_cache_hit_tokens", 0);
                long miss = JsonUtil.getLong(usage, "prompt_cache_miss_tokens", 0);
                if (hit == 0 && miss == 0) {
                    String details = JsonUtil.getObject(usage, "prompt_tokens_details");
                    hit = JsonUtil.getLong(details, "cached_tokens", 0);
                    if (hit == 0) {
                        hit = JsonUtil.getLong(usage, "cached_tokens", 0);
                    }
                    if (miss == 0 && prompt > 0) {
                        miss = Math.max(0, prompt - hit);
                    }
                }
                String prov = provider == null || provider.isBlank() ? "deepseek" : provider.trim().toLowerCase();
                StringBuilder payload = new StringBuilder();
                payload.append('{')
                        .append("\"ts\":").append(System.currentTimeMillis()).append(',')
                        .append("\"source\":\"NapCatFishBot\",")
                        .append("\"provider\":\"").append(JsonUtil.escape(prov)).append("\",")
                        .append("\"kind\":\"").append(JsonUtil.escape(kind == null ? "completion" : kind)).append("\",")
                        .append("\"model\":\"").append(JsonUtil.escape(model == null ? "" : model)).append("\",")
                        .append("\"promptTokens\":").append(prompt).append(',')
                        .append("\"completionTokens\":").append(completion).append(',')
                        .append("\"totalTokens\":").append(total).append(',')
                        .append("\"cacheHitTokens\":").append(hit).append(',')
                        .append("\"cacheMissTokens\":").append(miss).append(',')
                        .append("\"promptPreview\":\"").append(JsonUtil.escape(truncate(promptPreview, 6000))).append("\",")
                        .append("\"replyPreview\":\"").append(JsonUtil.escape(truncate(replyPreview, 1500))).append('"');
                if (billableChars > 0) {
                    payload.append(",\"billableChars\":").append(billableChars);
                }
                if (audioSeconds > 0) {
                    payload.append(",\"audioSeconds\":").append(String.format(java.util.Locale.US, "%.3f", audioSeconds));
                }
                if (error) {
                    payload.append(",\"error\":\"").append(JsonUtil.escape(truncate(body, 500))).append('"');
                }
                payload.append('}');
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(config.monitorUrl))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json; charset=utf-8")
                        .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    warnThrottled("监控上报 HTTP " + resp.statusCode());
                } else {
                    suppressed.set(0);
                    lastWarnAt.set(0);
                }
            } catch (Exception e) {
                warnThrottled("监控上报失败：" + root(e)
                        + "（ApiMonitor 未开？可先跑 ..\\ApiMonitor\\run.ps1，或把 monitor.enabled 设为 false）");
            }
        });
    }

    private void warnThrottled(String message) {
        long now = System.currentTimeMillis();
        long last = lastWarnAt.get();
        if (last == 0 || now - last >= WARN_COOLDOWN_MS) {
            if (lastWarnAt.compareAndSet(last, now)) {
                long n = suppressed.getAndSet(0);
                if (n > 0) {
                    System.err.println("[大肥鱼] " + message + "｜其间已跳过 " + n + " 次");
                } else {
                    System.err.println("[大肥鱼] " + message);
                }
                return;
            }
        }
        suppressed.incrementAndGet();
    }

    private static String root(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        String name = t.getClass().getSimpleName();
        String msg = t.getMessage();
        return (msg == null || msg.isBlank()) ? name : name;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
