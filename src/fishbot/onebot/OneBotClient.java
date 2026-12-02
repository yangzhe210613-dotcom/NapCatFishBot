package fishbot.onebot;

import java.net.http.WebSocket;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import fishbot.util.JsonUtil;

/**
 * OneBot 11 正向 WebSocket 薄封装。
 *
 * <ul>
 *   <li>{@link #send} — 发动作不阻塞（发消息够用）</li>
 *   <li>{@link #call} — 带 {@code echo=fish-req-*}，等 {@link #handleApiResponse} 配对回包</li>
 * </ul>
 *
 * <p>学习点：正向 WS 上事件与 API 回包混在同一条连接；用 echo 前缀区分「聊天事件」和「我们发起的请求」。</p>
 */
public final class OneBotClient {

    private final AtomicLong seq = new AtomicLong();
    private final Map<String, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
    private volatile WebSocket socket;
    private volatile Consumer<String> log = msg -> {
    };

    public void setLogger(Consumer<String> log) {
        this.log = log != null ? log : msg -> {
        };
    }

    public void attach(WebSocket socket) {
        this.socket = socket;
    }

    public void detach(WebSocket socket) {
        if (this.socket == socket) {
            this.socket = null;
        }
        for (CompletableFuture<String> f : pending.values()) {
            f.completeExceptionally(new IllegalStateException("WebSocket 已断开"));
        }
        pending.clear();
    }

    /** 若这是对我们某次 call 的响应，则完成对应 Future 并返回 true。 */
    public boolean handleApiResponse(String json) {
        String echo = JsonUtil.getString(json, "echo");
        if (echo.isBlank() || !echo.startsWith("fish-req-")) {
            return false;
        }
        CompletableFuture<String> future = pending.remove(echo);
        if (future == null) {
            return true;
        }
        future.complete(json);
        return true;
    }

    /** 发动作不等待回包（发群/私聊消息用这个）。echo 仅便于日志，不进入 pending。 */
    public void send(String action, String paramsJson) {
        WebSocket ws = socket;
        if (ws == null) {
            log.accept("发送失败：尚未连接");
            return;
        }
        String echo = "fish-" + System.nanoTime();
        String payload = "{\"action\":\"" + action + "\",\"params\":" + paramsJson
                + ",\"echo\":\"" + echo + "\"}";
        ws.sendText(payload, true).whenComplete((r, e) -> {
            if (e != null) {
                log.accept("发送失败：" + e);
            }
        });
    }

    /** 同步等待带 echo 的 API 结果 JSON。 */
    public String call(String action, String paramsJson, long timeoutMs) throws Exception {
        WebSocket ws = socket;
        if (ws == null) {
            throw new IllegalStateException("尚未连接 NapCat");
        }
        String echo = "fish-req-" + seq.incrementAndGet();
        CompletableFuture<String> future = new CompletableFuture<>();
        pending.put(echo, future);
        String payload = "{\"action\":\"" + action + "\",\"params\":" + paramsJson
                + ",\"echo\":\"" + echo + "\"}";
        try {
            ws.sendText(payload, true).join();
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.remove(echo);
            throw new TimeoutException("OneBot 调用超时：" + action);
        } catch (Exception e) {
            pending.remove(echo);
            throw e;
        }
    }
}
