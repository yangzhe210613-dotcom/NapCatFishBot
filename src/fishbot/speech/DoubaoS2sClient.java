package fishbot.speech;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import fishbot.agent.AgentConfig;
import fishbot.monitor.MonitorClient;
import fishbot.util.JsonUtil;

/**
 * 豆包 S2S-O2.0：文本指令 → WebSocket 收齐音频（日常说 / 唱歌）。
 *
 * <p>帧协议见 {@link RealtimeDialogFrames}。唱歌时常开 {@code enable_music}；
 * 输出 pcm 再封成 WAV，供 QQ 或后续 RVC 使用。</p>
 */
public final class DoubaoS2sClient {

    private static final String WS_URL =
            "wss://openspeech.bytedance.com/api/v3/realtime/dialogue";

    private final AgentConfig config;
    private final HttpClient http;
    private final MonitorClient monitor;
    private final BiConsumer<String, String> logger;

    public DoubaoS2sClient(
            AgentConfig config,
            HttpClient http,
            BiConsumer<String, String> logger) {
        this(config, http, null, logger);
    }

    public DoubaoS2sClient(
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
        return config.speechS2sReady();
    }

    /**
     * 文本 query → 收齐 PCM → 封 WAV。
     * 握手顺序：START_CONNECTION → START_SESSION → CHAT_TEXT_QUERY → 等 TTS 结束。
     *
     * @param prompt 如「请唱两句小星星，带感情」
     */
    public byte[] sing(String prompt) throws Exception {
        return sing(prompt, 0);
    }

    /**
     * @param maxAudioSeconds 本轮硬上限（秒）；≤0 时用配置默认，再夹到 {@code s2sMaxAudioSeconds}
     */
    public byte[] sing(String prompt, int maxAudioSeconds) throws Exception {
        if (!ready()) {
            throw new IllegalStateException("S2S 未就绪（需开通端到端实时语音 + speech.apiKey）");
        }
        String raw = prompt == null ? "" : prompt.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("空提示");
        }
        int maxSec = config.resolveS2sMaxAudioSeconds(maxAudioSeconds);
        int timeoutSec = Math.max(Math.max(30, config.speechS2sTimeoutSeconds), maxSec + 25);
        Session session = new Session(raw, maxSec);
        try {
            // Realtime 官方主鉴权仍是 App-ID + Access-Key；仅 apiKey 常 403
            WebSocket.Builder b = http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(20))
                    .header("X-Api-Resource-Id", config.resolvedS2sResourceId())
                    .header("X-Api-App-Key", "PlgvMymc7f3tQnJ6")
                    .header("X-Api-Connect-Id", UUID.randomUUID().toString());
            if (config.speechS2sAppAuth()) {
                b.header("X-Api-App-ID", config.speechS2sAppId.trim())
                        .header("X-Api-Access-Key", config.speechS2sAccessKey.trim());
            }
            if (SpeechAuth.ready(config)) {
                b.header("X-Api-Key", config.speechApiKey.trim());
            }
            try {
                WebSocket ws = b.buildAsync(URI.create(WS_URL), session)
                        .get(20, TimeUnit.SECONDS);
                session.attach(ws);
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable c = e.getCause() == null ? e : e.getCause();
                throw new IllegalStateException("S2S WebSocket 握手失败：" + c.getMessage()
                        + "（需 speech.s2sAppId + speech.s2sAccessKey；仅 apiKey 通常不够）", c);
            }

            session.sendJson(RealtimeDialogFrames.EVENT_START_CONNECTION, null, "{}");
            session.awaitEvent(RealtimeDialogFrames.EVENT_CONNECTION_STARTED, 15);

            session.sendJson(RealtimeDialogFrames.EVENT_START_SESSION, session.sessionId,
                    buildStartSessionJson(maxSec));
            session.awaitEvent(RealtimeDialogFrames.EVENT_SESSION_STARTED, 20);

            session.sendJson(RealtimeDialogFrames.EVENT_CHAT_TEXT_QUERY, session.sessionId,
                    "{\"content\":\"" + JsonUtil.escape(raw) + "\"}");
            session.awaitAudioDone(timeoutSec);

            byte[] pcm = session.pcmBytes();
            if (pcm.length == 0) {
                IllegalStateException empty = new IllegalStateException("S2S 无音频：" + session.hint());
                report(false, raw, empty.getMessage(), 0);
                throw empty;
            }
            double audioSec = pcm.length / 2.0 / 24000.0;
            byte[] wav = RealtimeDialogFrames.pcmS16leToWav(pcm, 24000, 1);
            log("info", "S2S 完成｜pcm=" + pcm.length + "B｜chunks=" + session.audioChunks
                    + "｜~" + String.format("%.1f", audioSec) + "s｜cap=" + maxSec + "s"
                    + (session.truncated ? "｜流式截断" : "")
                    + "｜speaker=" + config.speechS2sSpeaker
                    + (session.sawSing ? "｜tts_type=sing" : ""));
            report(true, raw, "(wav " + wav.length + "B"
                    + (session.sawSing ? "｜sing" : "")
                    + (session.truncated ? "｜cut" : "") + ")", audioSec);
            return wav;
        } catch (Exception e) {
            // 「无音频」已在上面 report 过，避免重复记账
            String msg = e.getMessage();
            if (msg == null || !msg.startsWith("S2S 无音频")) {
                report(false, raw, rootMessage(e), 0);
            }
            throw e;
        } finally {
            session.closeQuietly();
        }
    }

    private void report(boolean ok, String prompt, String replyOrErr, double audioSeconds) {
        if (monitor == null) {
            return;
        }
        // 文本 query ≈ 输入文本 token；输出按时长 ×25 tok/s 估（官方折算）
        long textTok = prompt == null ? 0 : prompt.codePointCount(0, prompt.length());
        long outTok = audioSeconds > 0 ? Math.round(audioSeconds * 25) : 0;
        String usage = "{\"usage\":{\"prompt_tokens\":" + textTok
                + ",\"completion_tokens\":" + outTok
                + ",\"total_tokens\":" + (textTok + outTok) + "}}";
        String model = config.resolvedS2sResourceId();
        monitor.report(
                "doubao",
                "s2s",
                model,
                prompt,
                ok ? replyOrErr : "",
                ok ? usage : String.valueOf(replyOrErr),
                textTok,
                audioSeconds,
                !ok);
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        String msg = t.getMessage();
        return (msg == null || msg.isBlank()) ? t.getClass().getSimpleName() : msg;
    }

    private String buildStartSessionJson(int maxAudioSeconds) {
        String bot = config.name == null || config.name.isBlank() ? "助手" : config.name.trim();
        if (bot.length() > 20) {
            bot = bot.substring(0, 20);
        }
        String speaker = config.speechS2sSpeaker.trim();
        return "{"
                + "\"asr\":{\"extra\":{}},"
                + "\"tts\":{"
                + "\"speaker\":\"" + JsonUtil.escape(speaker) + "\","
                + "\"audio_config\":{\"channel\":1,\"format\":\"pcm_s16le\",\"sample_rate\":24000},"
                + "\"extra\":{}"
                + "},"
                + "\"dialog\":{"
                + "\"bot_name\":\"" + JsonUtil.escape(bot) + "\","
                + "\"system_role\":\"" + JsonUtil.escape(musicSystemRole(maxAudioSeconds)) + "\","
                + "\"speaking_style\":\"" + JsonUtil.escape("自然、有感情") + "\","
                + "\"extra\":{"
                + "\"model\":\"" + JsonUtil.escape(config.speechS2sModel) + "\","
                + "\"enable_music\":" + config.speechS2sEnableMusic + ","
                + "\"input_mod\":\"text\""
                + "}"
                + "}"
                + "}";
    }

    /**
     * O2.0 + enable_music：曲库检索原词；人设必须禁止现场编词，否则会「像真歌但歌词是瞎编的」。
     */
    private String musicSystemRole(int maxAudioSeconds) {
        int cap = Math.max(5, maxAudioSeconds);
        String capStr = String.valueOf(cap);
        if (config.speechS2sEnableMusic) {
            return fishbot.util.PromptTexts.fmt("s2s-music-enabled",
                    "你是会唱歌的语音助手。必须用官方曲库原词；本轮总时长控制在" + cap + "秒以内。",
                    "cap", capStr);
        }
        return fishbot.util.PromptTexts.fmt("s2s-music-plain",
                "你擅长唱歌。本轮总时长必须控制在" + cap + "秒以内，唱完立刻停。",
                "cap", capStr);
    }

    private void log(String level, String msg) {
        if (logger != null) {
            logger.accept(level, msg);
        }
    }

    private final class Session implements WebSocket.Listener {
        final String sessionId = UUID.randomUUID().toString();
        private final String prompt;
        /** 24kHz s16le mono：秒数 × 48000 字节。 */
        private final int maxPcmBytes;
        private final LinkedBlockingQueue<RealtimeDialogFrames.Decoded> events =
                new LinkedBlockingQueue<>();
        private final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        private final ByteArrayOutputStream binaryBuf = new ByteArrayOutputStream();
        private final CompletableFuture<Void> audioDone = new CompletableFuture<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private WebSocket ws;
        private volatile String lastError = "";
        private volatile boolean sawSing;
        private volatile boolean gotAudio;
        private volatile boolean truncated;
        private final StringBuilder textBuf = new StringBuilder();

        Session(String prompt, int maxAudioSeconds) {
            this.prompt = prompt;
            int sec = Math.max(5, maxAudioSeconds);
            this.maxPcmBytes = sec * 24000 * 2;
        }

        void attach(WebSocket ws) {
            this.ws = ws;
        }

        void sendJson(int event, String sid, String json) {
            if (ws == null) {
                throw new IllegalStateException("WebSocket 未连接");
            }
            byte[] frame = RealtimeDialogFrames.encodeJsonEvent(event, sid, json);
            ws.sendBinary(ByteBuffer.wrap(frame), true);
        }

        void awaitEvent(int want, int timeoutSec) throws Exception {
            long deadline = System.nanoTime() + timeoutSec * 1_000_000_000L;
            while (true) {
                long left = Math.max(1L, (deadline - System.nanoTime()) / 1_000_000L);
                RealtimeDialogFrames.Decoded d = events.poll(left, TimeUnit.MILLISECONDS);
                if (d == null) {
                    throw new IllegalStateException("等待事件 " + want + " 超时｜" + hint());
                }
                handleSideEffects(d);
                if (d.isError()) {
                    throw new IllegalStateException(hint());
                }
                if (d.event() != null && d.event() == want) {
                    return;
                }
                // 非目标事件：音频/中间态已在 handleSideEffects 处理，继续等
                if (d.event() != null && d.event() == RealtimeDialogFrames.EVENT_SESSION_FAILED) {
                    throw new IllegalStateException(hint());
                }
            }
        }

        void awaitAudioDone(int timeoutSec) throws Exception {
            long deadline = System.nanoTime() + timeoutSec * 1_000_000_000L;
            while (!audioDone.isDone()) {
                long left = Math.max(1L, (deadline - System.nanoTime()) / 1_000_000L);
                RealtimeDialogFrames.Decoded d = events.poll(left, TimeUnit.MILLISECONDS);
                if (d == null) {
                    if (gotAudio && pcm.size() > 0) {
                        return;
                    }
                    throw new IllegalStateException("等待唱歌音频超时｜" + hint());
                }
                handleSideEffects(d);
                if (d.isError() || (d.event() != null
                        && d.event() == RealtimeDialogFrames.EVENT_SESSION_FAILED)) {
                    throw new IllegalStateException(hint());
                }
            }
            if (audioDone.isCompletedExceptionally()) {
                audioDone.getNow(null); // throw
            }
            if (!gotAudio || pcm.size() == 0) {
                throw new IllegalStateException("未收到唱歌音频｜" + hint());
            }
        }

        byte[] pcmBytes() {
            return pcm.toByteArray();
        }

        String hint() {
            if (lastError != null && !lastError.isBlank()) {
                return lastError;
            }
            if (textBuf.length() > 0) {
                return "模型文本：" + truncate(textBuf.toString(), 80);
            }
            return "prompt=" + truncate(prompt, 40);
        }

        void closeQuietly() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                if (ws != null) {
                    try {
                        sendJson(RealtimeDialogFrames.EVENT_FINISH_SESSION, sessionId, "{}");
                    } catch (Exception ignored) {
                    }
                    try {
                        sendJson(RealtimeDialogFrames.EVENT_FINISH_CONNECTION, null, "{}");
                    } catch (Exception ignored) {
                    }
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
                }
            } catch (Exception ignored) {
            }
            audioDone.complete(null);
        }

        private void handleSideEffects(RealtimeDialogFrames.Decoded d) {
            if (d.isError()) {
                lastError = "S2S error code=" + d.errorCode()
                        + (d.json() == null ? "" : " " + truncate(d.json(), 120));
                return;
            }
            Integer ev = d.event();
            if (ev != null) {
                if (ev == RealtimeDialogFrames.EVENT_SESSION_FAILED) {
                    lastError = d.json() == null ? "SessionFailed" : truncate(d.json(), 160);
                }
                if (ev == RealtimeDialogFrames.EVENT_TTS_SENTENCE_START && d.json() != null) {
                    String j = d.json();
                    if (j.contains("\"sing\"")) {
                        sawSing = true;
                    }
                    String t = JsonUtil.getString(j, "text");
                    if (!t.isBlank()) {
                        textBuf.append(t);
                    }
                }
                // 只认 TTS 结束；LLM_ENDED 过早收尾会截断后半段
                if (ev == RealtimeDialogFrames.EVENT_TTS_ENDED
                        || ev == RealtimeDialogFrames.EVENT_SESSION_FINISHED) {
                    if (gotAudio) {
                        audioDone.complete(null);
                    }
                }
            }
            if (d.isAudioPayload()) {
                appendPcm(d.payload());
            }
        }

        private byte oddLeftover = 0;
        private boolean hasOdd;
        private int audioChunks;

        private void appendPcm(byte[] chunk) {
            if (truncated || chunk == null || chunk.length == 0) {
                return;
            }
            try {
                // s16le 必须 2 字节对齐，否则听感会「结巴/破音」
                int off = 0;
                if (hasOdd) {
                    pcm.write(oddLeftover);
                    pcm.write(chunk[0]);
                    off = 1;
                    hasOdd = false;
                }
                int remain = chunk.length - off;
                if ((remain & 1) == 1) {
                    oddLeftover = chunk[chunk.length - 1];
                    hasOdd = true;
                    remain--;
                }
                if (remain > 0) {
                    int room = maxPcmBytes - pcm.size();
                    if (room <= 0) {
                        stopForMaxDuration();
                        return;
                    }
                    int write = Math.min(remain, room);
                    // 对齐：截断时保持偶数字节
                    if ((write & 1) == 1) {
                        write--;
                    }
                    if (write > 0) {
                        pcm.write(chunk, off, write);
                    }
                }
                audioChunks++;
                gotAudio = true;
                if (pcm.size() >= maxPcmBytes) {
                    stopForMaxDuration();
                }
            } catch (Exception e) {
                lastError = String.valueOf(e.getMessage());
            }
        }

        /** 达到本轮时长硬上限：先收尾 PCM，再 FinishSession 尽量停掉服务端继续生成。 */
        private void stopForMaxDuration() {
            if (truncated) {
                return;
            }
            truncated = true;
            hasOdd = false;
            gotAudio = pcm.size() > 0;
            audioDone.complete(null);
            try {
                if (ws != null && !closed.get()) {
                    sendJson(RealtimeDialogFrames.EVENT_FINISH_SESSION, sessionId, "{}");
                }
            } catch (Exception ignored) {
            }
            log("info", "S2S 流式截断｜已达 cap≈" + (maxPcmBytes / 48000) + "s｜FinishSession");
        }

        private void ingestBinary(byte[] bytes, boolean last) {
            try {
                binaryBuf.write(bytes);
                if (!last) {
                    return;
                }
                byte[] frame = binaryBuf.toByteArray();
                binaryBuf.reset();
                RealtimeDialogFrames.Decoded d = RealtimeDialogFrames.decode(frame);
                // 握手等待用队列；音频阶段也走队列，由 await* 消费
                events.offer(d);
            } catch (Exception e) {
                lastError = e.getMessage() == null ? "decode fail" : e.getMessage();
                audioDone.completeExceptionally(e);
            }
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            ingestBinary(bytes, last);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (!audioDone.isDone()) {
                if (gotAudio) {
                    audioDone.complete(null);
                } else {
                    lastError = "WS closed " + statusCode + " " + reason;
                    audioDone.completeExceptionally(new IllegalStateException(lastError));
                }
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            lastError = error == null ? "ws error" : String.valueOf(error.getMessage());
            if (!audioDone.isDone()) {
                audioDone.completeExceptionally(
                        error == null ? new IllegalStateException(lastError) : error);
            }
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
