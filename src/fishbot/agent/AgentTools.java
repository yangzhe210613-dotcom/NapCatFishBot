package fishbot.agent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fishbot.memory.LongTermMemory;
import fishbot.onebot.OneBotClient;
import fishbot.schedule.Reminder;
import fishbot.schedule.ReminderService;
import fishbot.search.QwenSearchClient;
import fishbot.speech.DoubaoS2sClient;
import fishbot.speech.DoubaoTtsClient;
import fishbot.speech.RvcClient;
import fishbot.util.JsonUtil;
import fishbot.util.PromptTexts;

/**
 * Agent Loop 的「本地双手」：模型 function-call → 这里执行 → 结果塞回下一轮 messages。
 *
 * <h2>工具一览</h2>
 * <ul>
 *   <li>{@code web_search} — 百炼 Qwen {@code enable_search}</li>
 *   <li>{@code fetch_url} — DeepSeek Fetch 拉网页摘要</li>
 *   <li>{@code memory_*} / {@code reminder_*} — 本机长记与定时</li>
 *   <li>{@code speak} — 豆包 TTS → QQ 语音</li>
 *   <li>{@code sing} — S2S 唱歌 →（可选 Applio RVC）→ QQ 语音</li>
 * </ul>
 *
 * <p>{@link #voiceDelivered}：本轮已成功发音频后，主流程通常不再追发文字，避免「又说又打字」。</p>
 */
public final class AgentTools {

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE HH:mm:ss", Locale.CHINA);
    /** 从 Agent 胡写的 prompt 里抠歌名。 */
    private static final Pattern SONG_TITLE = Pattern.compile("《([^》]{1,40})》");

    private final AgentConfig config;
    private final HttpClient http;
    private final LongTermMemory longMemory;
    private final ReminderService reminders;
    private final BiConsumer<String, String> logger;
    private final QwenSearchClient qwenSearch;
    private final DoubaoTtsClient tts;
    private final DoubaoS2sClient s2s;
    private final RvcClient rvc;
    private final OneBotClient oneBot;
    /** 本轮是否已成功发出语音（speak/sing）；发出后不再跟文字。 */
    private final AtomicBoolean voiceDelivered = new AtomicBoolean(false);
    private final AtomicReference<String> lastVoiceNote = new AtomicReference<>("");

    public AgentTools(
            AgentConfig config,
            LongTermMemory longMemory,
            ReminderService reminders,
            BiConsumer<String, String> logger,
            DoubaoTtsClient tts,
            DoubaoS2sClient s2s,
            OneBotClient oneBot) {
        this.config = config;
        this.longMemory = longMemory;
        this.reminders = reminders;
        this.logger = logger;
        this.tts = tts;
        this.s2s = s2s;
        this.oneBot = oneBot;
        this.rvc = RvcClient.create(config, logger);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.qwenSearch = config.searchEnabled
                ? new QwenSearchClient(config, logger)
                : null;
    }

    /** 当前轮次执行上下文（由 FishAgent 注入）。 */
    public record Ctx(
            long groupId,
            long userId,
            String userName,
            boolean owner,
            String memoryKey) {
    }

    /** 每轮对话开始前清空语音标记。 */
    public void beginTurn() {
        voiceDelivered.set(false);
        lastVoiceNote.set("");
    }

    /** 本轮是否已成功发出语音；读取后不清空（配合 {@link #takeVoiceDelivered}）。 */
    public boolean voiceDelivered() {
        return voiceDelivered.get();
    }

    /** 取出并清除「已发语音」标记；true 表示勿再发文字。 */
    public boolean takeVoiceDelivered() {
        return voiceDelivered.getAndSet(false);
    }

    /** 写入短期记忆用的语音摘要（如 {@code [语音] …}）。 */
    public String lastVoiceNote() {
        String n = lastVoiceNote.get();
        return n == null ? "" : n;
    }

    private void markVoiceDelivered(String kind, String text) {
        voiceDelivered.set(true);
        String preview = text == null ? "" : text.trim();
        lastVoiceNote.set("[" + kind + "] " + truncate(preview, 80));
    }

    /** 供 Chat Completions 的 tools JSON 数组（不含外层方括号时用完整数组）。 */
    public String toolsJsonArray() {
        List<String> tools = new ArrayList<>();
        String s2sDef = String.valueOf(config.speechS2sDefaultMaxAudioSeconds);
        String s2sMax = String.valueOf(config.speechS2sMaxAudioSeconds);
        tools.add(fn(
                "get_current_time",
                PromptTexts.get("tool-get-current-time",
                        "获取当前北京时间（年月日星期时分秒）。问几点/几号时优先用这个，不要为此去联网。"),
                "{\"type\":\"object\",\"properties\":{}}"));
        if (config.searchEnabled) {
            tools.add(fn(
                    "web_search",
                    PromptTexts.get("tool-web-search", "联网搜索公开网页。闲聊不要搜。"),
                    "{\"type\":\"object\",\"properties\":{"
                            + "\"query\":{\"type\":\"string\",\"description\":\"搜索关键词，简洁具体\"},"
                            + "\"ori_question\":{\"type\":\"string\",\"description\":\"用户原话，可选\"}"
                            + "},\"required\":[\"query\"]}"));
            tools.add(fn(
                    "fetch_url",
                    PromptTexts.get("tool-fetch-url", "抓取指定 URL 页面正文（Markdown）。"),
                    "{\"type\":\"object\",\"properties\":{"
                            + "\"url\":{\"type\":\"string\",\"description\":\"http(s) 链接\"}"
                            + "},\"required\":[\"url\"]}"));
        }
        if (config.memoryEnabled && longMemory != null) {
            tools.add(fn(
                    "save_memory",
                    PromptTexts.get("tool-save-memory", "把值得长期记住的稳定事实写入当前发言人的记忆。"),
                    "{\"type\":\"object\",\"properties\":{"
                            + "\"fact\":{\"type\":\"string\",\"description\":\"一句清晰事实\"}"
                            + "},\"required\":[\"fact\"]}"));
        }
        if (config.reminderEnabled && reminders != null) {
            tools.add(fn(
                    "schedule_reminder",
                    PromptTexts.get("tool-schedule-reminder", "为当前用户设置相对时间提醒（分钟）。"),
                    "{\"type\":\"object\",\"properties\":{"
                            + "\"delay_minutes\":{\"type\":\"number\",\"description\":\"多少分钟后提醒，至少 0.1\"},"
                            + "\"content\":{\"type\":\"string\",\"description\":\"提醒内容\"}"
                            + "},\"required\":[\"delay_minutes\",\"content\"]}"));
        }
        if (config.speechTtsReady() && tts != null && oneBot != null) {
            tools.add(fn(
                    "speak",
                    PromptTexts.fmt("tool-speak",
                            "用语音把话发给对方（豆包 TTS）。尽量不超过 " + config.speechTtsMaxChars + " 字。",
                            "ttsMaxChars", String.valueOf(config.speechTtsMaxChars)),
                    "{\"type\":\"object\",\"properties\":{"
                            + "\"text\":{\"type\":\"string\",\"description\":\"要念出来的话\"}"
                            + "},\"required\":[\"text\"]}"));
        }
        if (config.speechS2sReady() && s2s != null && oneBot != null) {
            tools.add(fn(
                    "sing",
                    PromptTexts.fmt("tool-sing",
                            "用火山 S2S 唱歌。未说时长约" + s2sDef + "，最长" + s2sMax + "。",
                            "s2sDefault", s2sDef, "s2sMax", s2sMax),
                    "{\"type\":\"object\",\"properties\":{"
                            + "\"prompt\":{\"type\":\"string\",\"description\":\""
                            + JsonUtil.escape(PromptTexts.get("tool-sing-prompt-param",
                            "强约束点歌指令。例：【严格执行要求】只唱《歌名》…"))
                            + "\"},"
                            + "\"maxSeconds\":{\"type\":\"integer\",\"description\":\""
                            + JsonUtil.escape(PromptTexts.fmt("tool-sing-maxseconds-param",
                            "本轮期望最长秒数；未说时长约" + s2sDef + "，上限" + s2sMax,
                            "s2sDefault", s2sDef, "s2sMax", s2sMax))
                            + "\"}"
                            + "},\"required\":[\"prompt\"]}"));
        }
        return "[" + String.join(",", tools) + "]";
    }

    /**
     * 执行模型给出的 tool_call；返回值会作为 {@code role=tool} 内容塞回下一轮请求。
     * 未知工具名返回可读错误，让模型换招而不是崩掉整轮。
     */
    public String execute(String name, String argsJson, Ctx ctx) {
        try {
            return switch (name == null ? "" : name) {
                case "get_current_time" -> "当前北京时间：" + ZonedDateTime.now(BEIJING).format(TIME_FMT);
                case "web_search" -> webSearch(argsJson);
                case "fetch_url" -> fetchUrl(argsJson);
                case "save_memory" -> saveMemory(argsJson, ctx);
                case "schedule_reminder" -> scheduleReminder(argsJson, ctx);
                case "speak" -> speak(argsJson, ctx);
                case "sing" -> sing(argsJson, ctx);
                default -> "未知工具：" + name;
            };
        } catch (Exception e) {
            String brief = truncate(e.getMessage(), 120);
            log("warn", "工具 " + name + " 失败：" + brief);
            return "工具执行失败：" + brief;
        }
    }

    /** TTS → 临时 mp3 → OneBot record（file://）；成功则 {@link #markVoiceDelivered}。 */
    private String speak(String argsJson, Ctx ctx) throws Exception {
        if (tts == null || !tts.ready() || oneBot == null) {
            return "语音合成未启用（需配置 speech.apiKey 与 speech.voiceId）";
        }
        if (ctx == null) {
            return "缺少会话上下文";
        }
        String text = JsonUtil.getString(argsJson, "text").trim();
        if (text.isBlank()) {
            return "缺少 text";
        }
        boolean truncated = false;
        if (text.length() > config.speechTtsMaxChars) {
            text = text.substring(0, config.speechTtsMaxChars);
            truncated = true;
        }
        byte[] mp3 = tts.synthesize(text);
        sendVoice(ctx.groupId(), ctx.userId(), mp3);
        markVoiceDelivered("语音", text);
        log("info", "Agent 工具 speak：" + truncate(text, 40)
                + (truncated ? "（已截断）" : ""));
        return truncated
                ? "已语音发送（截断至 " + config.speechTtsMaxChars + " 字）：" + text
                        + "。勿再回复文字。"
                : "已语音发送：" + text + "。勿再回复文字。";
    }

    /** S2S 出 wav → 可选 RVC → 发 QQ 语音；链路失败时返回可读错误给模型。 */
    private String sing(String argsJson, Ctx ctx) throws Exception {
        if (s2s == null || !s2s.ready() || oneBot == null) {
            return "S2S 唱歌未启用（需 speech.s2sEnabled 与端到端实时语音开通）";
        }
        if (ctx == null) {
            return "缺少会话上下文";
        }
        String prompt = JsonUtil.getString(argsJson, "prompt").trim();
        if (prompt.isBlank()) {
            prompt = JsonUtil.getString(argsJson, "text").trim();
        }
        if (prompt.isBlank()) {
            return "缺少 prompt";
        }
        long askedMax = JsonUtil.getLong(argsJson, "maxSeconds", 0);
        int maxSec = config.resolveS2sMaxAudioSeconds(askedMax);
        // 保留模型强约束；仅压掉整段自创歌词，并带上本轮时长上限
        prompt = normalizeSingPrompt(prompt, maxSec);
        byte[] wav = s2s.sing(prompt, maxSec);
        // 唱歌 PCM/WAV 常 >1MB：base64 塞 WS 易导致 NapCat/QQ 转码卡顿结巴，改落盘 file://
        Path s2sFile = writeTempVoicePath(wav);
        Path sendFile = s2sFile;
        boolean usedRvc = false;
        if (rvc != null && rvc.ready()) {
            try {
                sendFile = rvc.convert(s2sFile);
                usedRvc = true;
                // RVC 成功后原唱可立刻删
                deleteQuietly(s2sFile);
            } catch (Exception e) {
                log("warn", "RVC 失败：" + e.getMessage());
                if (!config.rvcFallbackOnFail) {
                    deleteQuietly(s2sFile);
                    throw e;
                }
                log("warn", "RVC 失败，回退发送 S2S 原唱");
            }
        }
        sendVoiceFile(ctx.groupId(), ctx.userId(), sendFile);
        // NapCat（尤其 Docker）可能异步读盘：多留一会再删
        scheduleDelete(sendFile, 60_000L);
        markVoiceDelivered(usedRvc ? "唱歌(RVC)" : "唱歌", prompt);
        log("info", "Agent 工具 sing｜cap=" + maxSec + "s：" + truncate(prompt, 48)
                + (usedRvc ? "｜RVC" : (rvc != null ? "｜RVC回退原唱" : "")));
        return "已唱歌发送（≤" + maxSec + "s）：" + truncate(prompt, 60) + "。勿再回复文字。";
    }

    private void sendVoice(long groupId, long userId, byte[] audio) {
        sendVoice(groupId, userId, audio, false);
    }

    /**
     * @param preferFile 大文件（唱歌）优先写临时文件用 file://，避免巨型 base64。
     */
    private void sendVoice(long groupId, long userId, byte[] audio, boolean preferFile) {
        if (audio == null || audio.length == 0) {
            throw new IllegalStateException("空语音数据");
        }
        if (preferFile || audio.length > 180_000) {
            Path file = writeTempVoicePath(audio);
            sendVoiceFile(groupId, userId, file);
            scheduleDelete(file, 60_000L);
            return;
        }
        String fileRef = "base64://" + Base64.getEncoder().encodeToString(audio);
        String messageArray = "[{\"type\":\"record\",\"data\":{\"file\":\""
                + JsonUtil.escape(fileRef) + "\"}}]";
        sendRecordMessage(groupId, userId, messageArray);
    }

    private Path writeTempVoicePath(byte[] audio) {
        try {
            Path dir = Path.of("data", "tmp-voice");
            if (config.groupContextDir != null && config.groupContextDir.getParent() != null) {
                dir = config.groupContextDir.getParent().resolve("tmp-voice");
            }
            Files.createDirectories(dir);
            boolean wav = audio.length >= 12
                    && audio[0] == 'R' && audio[1] == 'I'
                    && audio[2] == 'F' && audio[3] == 'F';
            String ext = wav ? ".wav" : ".mp3";
            Path file = dir.resolve("s2s-" + UUID.randomUUID() + ext);
            Files.write(file, audio);
            return file.toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new IllegalStateException("写临时语音失败：" + e.getMessage(), e);
        }
    }

    /** 已落盘的语音文件用 file:// 发给 NapCat（Docker 时需把同路径挂进容器）。 */
    private void sendVoiceFile(long groupId, long userId, Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            throw new IllegalStateException("语音文件不存在：" + file);
        }
        String fileRef = file.toAbsolutePath().normalize().toUri().toString();
        try {
            log("info", "语音走文件发送｜" + Files.size(file) + "B → " + fileRef);
        } catch (Exception ignored) {
            log("info", "语音走文件发送 → " + fileRef);
        }
        String messageArray = "[{\"type\":\"record\",\"data\":{\"file\":\""
                + JsonUtil.escape(fileRef) + "\"}}]";
        sendRecordMessage(groupId, userId, messageArray);
    }

    /** 发语音并核对 OneBot 回包；失败时抛错（避免误报「已发」）。 */
    private void sendRecordMessage(long groupId, long userId, String messageArray) {
        String action;
        String params;
        if (groupId > 0) {
            action = "send_group_msg";
            params = "{\"group_id\":" + groupId + ",\"message\":" + messageArray + "}";
        } else if (userId > 0) {
            action = "send_private_msg";
            params = "{\"user_id\":" + userId + ",\"message\":" + messageArray + "}";
        } else {
            throw new IllegalStateException("无群/私聊目标");
        }
        try {
            String resp = oneBot.call(action, params, Math.max(30_000L, config.speechTimeoutSeconds * 1000L));
            long retcode = JsonUtil.getLong(resp, "retcode", -1);
            if (retcode != 0) {
                String msg = JsonUtil.getString(resp, "message");
                if (msg.isBlank()) {
                    msg = JsonUtil.getString(resp, "wording");
                }
                throw new IllegalStateException("OneBot 发语音失败 retcode=" + retcode
                        + (msg.isBlank() ? "" : "｜" + msg)
                        + "（若 NapCat 在 Docker：请把宿主机 data/tmp-voice 按相同绝对路径挂进容器）");
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("发语音失败：" + e.getMessage(), e);
        }
    }

    private void scheduleDelete(Path file, long delayMs) {
        if (file == null) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(Math.max(0L, delayMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            deleteQuietly(file);
        }, "tmp-voice-cleanup");
        t.setDaemon(true);
        t.start();
    }

    private void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            if (Files.deleteIfExists(file)) {
                log("info", "已清理临时语音｜" + file.getFileName());
            }
        } catch (Exception e) {
            log("warn", "清理临时语音失败：" + file.getFileName() + "｜" + e.getMessage());
        }
    }

    private String webSearch(String argsJson) throws Exception {
        String query = JsonUtil.getString(argsJson, "query").trim();
        if (query.isBlank()) {
            // arguments 有时是嵌套转义，再兜底
            query = argsJson == null ? "" : argsJson.replaceAll("[\"{}]", " ").trim();
        }
        if (query.isBlank()) {
            return "缺少 query";
        }
        if (query.length() > 128) {
            query = query.substring(0, 128);
        }
        if (qwenSearch == null) {
            return "联网搜索未启用";
        }
        String ori = JsonUtil.getString(argsJson, "ori_question").trim();
        log("info", "Agent 工具 web_search → Qwen：" + truncate(query, 60));
        return qwenSearch.search(query, ori);
    }

    private String fetchUrl(String argsJson) throws Exception {
        String url = JsonUtil.getString(argsJson, "url").trim();
        if (url.isBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return "缺少有效 url";
        }
        String body = "{\"url\":\"" + JsonUtil.escape(url) + "\"}";
        String resp = postJson(config.baseUrl + "/v1/tools/fetch", body,
                Math.min(60, config.searchTimeoutSeconds));
        String title = JsonUtil.getString(resp, "title");
        String content = JsonUtil.getString(resp, "content");
        if (content.isBlank()) {
            return "页面无正文：" + url;
        }
        log("info", "Agent 工具 fetch_url：" + truncate(url, 80));
        return "标题：" + (title.isBlank() ? "(无)" : title) + "\n正文：\n" + truncate(content, 3500);
    }

    private String saveMemory(String argsJson, Ctx ctx) throws Exception {
        if (longMemory == null || ctx == null || ctx.memoryKey() == null) {
            return "记忆未启用";
        }
        String fact = JsonUtil.getString(argsJson, "fact").trim();
        if (fact.isBlank()) {
            return "缺少 fact";
        }
        int limit = ctx.owner() ? config.memoryOwnerMaxFacts : config.memoryMaxFacts;
        String saved = longMemory.remember(ctx.memoryKey(), fact, "agent-tool", limit);
        if (saved == null) {
            return "当前记忆已达上限，请联系主人整理哦";
        }
        if (saved.isEmpty()) {
            return "fact 无效";
        }
        log("info", "Agent 工具 save_memory：" + truncate(fact, 60));
        return "已记住：" + saved;
    }

    private String scheduleReminder(String argsJson, Ctx ctx) {
        if (reminders == null || ctx == null) {
            return "提醒未启用";
        }
        double minutes = JsonUtil.getDouble(argsJson, "delay_minutes", -1);
        String content = JsonUtil.getString(argsJson, "content").trim();
        if (minutes < 0.1 || content.isBlank()) {
            return "需要 delay_minutes（≥0.1）和 content";
        }
        long delayMs = Math.round(minutes * 60_000L);
        String label = minutes < 1
                ? Math.round(minutes * 60) + "秒"
                : (minutes == Math.rint(minutes)
                        ? ((int) minutes) + "分钟"
                        : String.format(Locale.ROOT, "%.1f分钟", minutes));
        ReminderService.Parsed parsed = new ReminderService.Parsed(delayMs, label, "");
        Reminder r = reminders.schedule(
                ctx.groupId(),
                ctx.userId(),
                ctx.userName(),
                ctx.userId(),
                ctx.userName(),
                parsed,
                content);
        log("info", "Agent 工具 schedule_reminder：" + label + " → " + truncate(content, 40));
        return reminders.confirmText(r) + "（id=" + r.id() + "）";
    }

    private String postJson(String url, String jsonBody, int timeoutSec) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(10, timeoutSec)))
                .header("Authorization", "Bearer " + config.apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + ": "
                    + truncate(resp.body(), 200));
        }
        return resp.body() == null ? "" : resp.body();
    }

    private static String fn(String name, String description, String parametersJson) {
        return "{\"type\":\"function\",\"function\":{"
                + "\"name\":\"" + JsonUtil.escape(name) + "\","
                + "\"description\":\"" + JsonUtil.escape(description) + "\","
                + "\"parameters\":" + parametersJson
                + "}}";
    }

    /**
     * 整理点歌 prompt：保留模型的强约束（句数/起始句/时长），只压掉整段自创歌词倾销。
     */
    static String normalizeSingPrompt(String raw) {
        return normalizeSingPrompt(raw, 15);
    }

    static String normalizeSingPrompt(String raw, int maxSeconds) {
        String p = raw == null ? "" : raw.trim();
        if (p.isEmpty()) {
            return p;
        }
        int cap = Math.max(5, maxSeconds);
        boolean strong = p.contains("严格执行") || p.contains("必须")
                || p.contains("立刻停止") || p.contains("总时长") || p.contains("禁止演唱");
        Matcher title = SONG_TITLE.matcher(p);
        if (title.find()) {
            String name = title.group(1).trim();
            if (strong) {
                if (!p.contains("曲库") && !p.contains("原词") && !p.contains("禁止自己编")) {
                    p = "请用官方曲库原词。" + p;
                }
                if (!p.contains("秒")) {
                    p = p + " 总时长严格控制在" + cap + "秒以内。";
                }
                if (p.length() > 320) {
                    p = p.substring(0, 320);
                }
                return p;
            }
            return PromptTexts.fmt("sing-fallback-titled",
                    "【严格执行要求】只唱《" + name + "》官方曲库原词一小段，总时长控制在" + cap + "秒以内。",
                    "name", name, "cap", String.valueOf(cap));
        }
        // 很长多半是模型自带了「歌词」；压短并强制曲库
        if (p.length() > 120 || countNewlines(p) >= 3) {
            String shortAsk = p.replace('\n', ' ').replaceAll("\\s+", " ");
            if (shortAsk.length() > 72) {
                shortAsk = shortAsk.substring(0, 72);
            }
            return PromptTexts.fmt("sing-fallback-long",
                    "【严格执行要求】请用官方曲库原词演唱，总时长控制在" + cap + "秒以内。用户点歌：" + shortAsk,
                    "cap", String.valueOf(cap), "shortAsk", shortAsk);
        }
        if (!p.contains("曲库") && !p.contains("原词") && !p.contains("不要编") && !p.contains("禁止自己编")) {
            p = PromptTexts.get("sing-prefix-official", "请用官方曲库原词演唱，禁止自己编歌词。") + p;
        }
        if (!p.contains("秒")) {
            p = p + " 总时长控制在" + cap + "秒以内，唱完立刻停止。";
        }
        if (p.length() > 320) {
            p = p.substring(0, 320);
        }
        return p;
    }

    private static int countNewlines(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                n++;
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

    private void log(String level, String msg) {
        if (logger != null) {
            logger.accept(level, msg);
        }
    }
}
