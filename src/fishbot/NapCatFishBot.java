package fishbot;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;

import fishbot.agent.AgentConfig;
import fishbot.agent.FishAgent;
import fishbot.onebot.OneBotClient;
import fishbot.util.BotLog;
import fishbot.util.JsonUtil;

/**
 * 进程入口：连 NapCat → 拆事件 → 交给 {@link fishbot.agent.FishAgent}。
 *
 * <h2>学习路径</h2>
 * <ol>
 *   <li>{@link #main}：读 {@code config/agent.json}，建 {@link fishbot.onebot.OneBotClient} + Agent，死循环重连</li>
 *   <li>{@link Listener}：收 WebSocket 文本帧；拼完整 JSON 后 {@code handleEvent}</li>
 *   <li>{@code handleEvent}：先给 OneBot 消化 API 回包；再过滤非 message / 自己发的；组装 {@code Incoming}</li>
 *   <li>调用 {@link fishbot.agent.FishAgent#maybeReply}；回调里用 OneBot {@code send_*} 回 QQ</li>
 * </ol>
 *
 * <p>用法：{@code java NapCatFishBot [配置路径]}，默认 {@code config/agent.json}。</p>
 */
public final class NapCatFishBot {

    private static final Pattern POST_TYPE_MESSAGE =
            Pattern.compile("\"post_type\"\\s*:\\s*\"message\"");
    private static final Pattern POST_TYPE_MESSAGE_SENT =
            Pattern.compile("\"post_type\"\\s*:\\s*\"message_sent\"");

    public static void main(String[] args) throws Exception {
        Path configPath = Path.of("config/agent.json");
        String hostOverride = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--host=")) {
                hostOverride = a.substring("--host=".length()).trim();
            } else if ("--host".equals(a) && i + 1 < args.length) {
                hostOverride = args[++i].trim();
            } else if (!a.startsWith("-")) {
                configPath = Path.of(a);
            }
        }
        AgentConfig config = AgentConfig.load(configPath, hostOverride);
        // data/logs：与终端同内容落盘，保留 30 天
        Path logDir = config.memoryDir != null && config.memoryDir.getParent() != null
                ? config.memoryDir.getParent().resolve("logs")
                : Path.of("data", "logs");
        BotLog.init(logDir, 30);
        String url = withToken(config.wsUrl, config.accessToken);

        OneBotClient oneBot = new OneBotClient();
        oneBot.setLogger(NapCatFishBot::log);

        FishAgent agent = new FishAgent(config, oneBot, (level, msg) -> {
            if ("error".equals(level)) {
                log("错误：" + msg);
            } else if ("warn".equals(level)) {
                log("警告：" + msg);
            } else {
                log(msg);
            }
        });

        String owners = config.ownerIds.isEmpty()
                ? "未设置"
                : config.ownerIds.stream().map(String::valueOf).reduce((a, b) -> a + "," + b).orElse("未设置");
        String speechLabel = !config.speechAsrReady()
                ? "关闭"
                : ("ASR/" + config.speechAsrResourceId
                        + (config.speechTtsReady() ? "+TTS" : "（无 voiceId）"));
        log("大肥鱼启动｜人设：" + config.name
                + "｜主人：" + owners
                + "｜长期记忆：" + (config.memoryEnabled ? config.memoryDir : "关闭")
                + "｜群语境：" + config.groupContextDir
                + (config.historyBackfill ? "（重启回填开）" : "（重启回填关）")
                + "｜模型：" + config.model
                + "｜识图：" + (config.visionEnabled ? config.visionModel : "关闭")
                + "｜听说：" + speechLabel
                + "｜监控：" + (config.monitorEnabled ? config.monitorUrl : "关闭")
                + "｜触发：" + config.triggerMode
                + "｜非活跃插话：" + Math.round(config.interjectProbability * 100) + "%"
                + "｜活跃窗：" + (config.activeWindowMs / 1000) + "s"
                + "｜host：" + config.host
                + "｜WS：" + url);

        Runtime.getRuntime().addShutdownHook(new Thread(agent::shutdown));

        while (true) {
            Listener listener = new Listener(agent, oneBot);
            try {
                HttpClient client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .build();
                client.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .buildAsync(URI.create(url), listener)
                        .join();
                log("已连接 NapCat，等待消息……（Ctrl+C 退出）");
                agent.onConnected();
                listener.awaitClose();
            } catch (Exception e) {
                Throwable cause = e;
                while (cause.getCause() != null) {
                    cause = cause.getCause();
                }
                if (cause instanceof java.net.ConnectException) {
                    log("连接失败：WebSocket 端口没有监听。请确认 NapCat 已启动并登录，"
                            + "且 OneBot 正向 WS 已开启（默认 3001）。");
                } else {
                    log("连接失败：" + cause);
                }
            }
            log("3 秒后重连……");
            Thread.sleep(3000);
        }
    }

    /**
     * 正向 WS 监听器。注意：JDK HttpClient 可能把一条 JSON 拆成多段 {@code onText}，
     * 要用 {@link #partial} 拼到 {@code last=true} 再解析。
     */
    private static final class Listener implements WebSocket.Listener {

        private final FishAgent agent;
        private final OneBotClient oneBot;
        private final CountDownLatch closed = new CountDownLatch(1);
        /** 未收齐的文本帧缓冲（WebSocket 分片）。 */
        private final StringBuilder partial = new StringBuilder();
        private volatile WebSocket socket;

        Listener(FishAgent agent, OneBotClient oneBot) {
            this.agent = agent;
            this.oneBot = oneBot;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            this.socket = webSocket;
            oneBot.attach(webSocket);
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                String json = partial.toString();
                partial.setLength(0);
                handleEvent(json);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            oneBot.detach(webSocket);
            log("连接已关闭（" + statusCode + " " + reason + "）");
            closed.countDown();
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            oneBot.detach(webSocket);
            log("连接出错：" + error);
            closed.countDown();
        }

        void awaitClose() throws InterruptedException {
            closed.await();
        }

        private void handleEvent(String json) {
            // 1) 带 echo=fish-req-* 的是我们对 call() 的回包（历史、get_record 等），不要当聊天处理
            if (oneBot.handleApiResponse(json)) {
                return;
            }
            // 2) 只要真正的收信事件；message_sent 是 Bot 自己发出去的同步，忽略防回声
            if (!POST_TYPE_MESSAGE.matcher(json).find()) {
                return;
            }
            if (POST_TYPE_MESSAGE_SENT.matcher(json).find()) {
                return;
            }

            long selfId = JsonUtil.getLong(json, "self_id");
            long groupId = JsonUtil.getLong(json, "group_id");
            long userId = JsonUtil.getLong(json, "user_id");
            if (userId > 0 && userId == selfId) {
                return;
            }

            String raw = JsonUtil.getString(json, "raw_message");
            String senderName = "";
            String senderObj = JsonUtil.getObject(json, "sender");
            if (!senderObj.isEmpty()) {
                senderName = JsonUtil.getString(senderObj, "card");
                if (senderName.isBlank()) {
                    senderName = JsonUtil.getString(senderObj, "nickname");
                }
            }

            if (groupId > 0) {
                log("收到群 " + groupId + " 里 " + display(senderName, userId) + "：" + raw);
            } else if (userId > 0) {
                log("收到私聊 " + display(senderName, userId) + "：" + raw);
            } else {
                return;
            }

            FishAgent.Incoming incoming = new FishAgent.Incoming(selfId, groupId, userId, senderName, raw);
            agent.maybeReply(incoming, (isGroup, reply) -> {
                String text = chatStyle(reply);
                if (text.isEmpty()) {
                    return;
                }
                // 用 message 段数组，减少特殊字符把整段 JSON 弄崩的概率
                String safe = JsonUtil.escape(text);
                String messageArray = "[{\"type\":\"text\",\"data\":{\"text\":\"" + safe + "\"}}]";
                if (isGroup) {
                    oneBot.send("send_group_msg",
                            "{\"group_id\":" + groupId + ",\"message\":" + messageArray + "}");
                } else {
                    oneBot.send("send_private_msg",
                            "{\"user_id\":" + userId + ",\"message\":" + messageArray + "}");
                }
                log("已回复：" + preview(text));
            });
        }
    }

    /**
     * QQ 聊天习惯：句尾不加句号。
     * 只去掉每行末尾和整段结尾的「。」，保留行内句号与省略号。
     */
    public static String chatStyle(String text) {
        if (text == null) {
            return "";
        }
        String t = text.replaceAll("。[ \\t]*(?=\\r?\\n)", "");
        t = t.replaceAll("。+[ \\t]*$", "");
        return t.trim();
    }

    private static String withToken(String baseUrl, String token) {
        if (token == null || token.isEmpty()) {
            return baseUrl;
        }
        String sep = baseUrl.contains("?") ? "&" : "?";
        return baseUrl + sep + "access_token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
    }

    private static String display(String name, long userId) {
        return (name == null || name.isBlank()) ? String.valueOf(userId) : name + "(" + userId + ")";
    }

    private static String preview(String text) {
        String oneLine = text.replace('\n', ' ');
        return oneLine.length() <= 80 ? oneLine : oneLine.substring(0, 80) + "…";
    }

    private static void log(String message) {
        BotLog.info(message);
    }

    private NapCatFishBot() {
    }
}
