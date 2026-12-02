package fishbot.llm;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import fishbot.agent.AgentConfig;
import fishbot.memory.ConversationMemory;
import fishbot.memory.GroupChatContext;
import fishbot.memory.LongTermMemory;
import fishbot.monitor.MonitorClient;
import fishbot.util.JsonUtil;
import fishbot.util.PromptTexts;

/**
 * DeepSeek（OpenAI 兼容）HTTP 客户端。
 *
 * <ul>
 *   <li>{@link #chat} — 单次补全；拼装时 system 只放固定人设，利于前缀缓存</li>
 *   <li>{@link #chatAgent} — 工具循环：assistant tool_calls → {@link fishbot.agent.AgentTools#execute} → 再请求</li>
 * </ul>
 *
 * <p>识图时换 {@code visionModel}，并把 image_url 放进多模态 content。</p>
 */
public final class DeepSeekClient {

    private final AgentConfig config;
    private final HttpClient http;
    private final MonitorClient monitor;

    public DeepSeekClient(AgentConfig config) {
        this.config = config;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(20, config.timeoutSeconds)))
                .build();
        this.monitor = new MonitorClient(config, http);
    }

    public String chat(List<ConversationMemory.Turn> history, String userText, String memoryBlock, String contextBlock)
            throws Exception {
        return chat(history, userText, memoryBlock, contextBlock, List.of());
    }

    /**
     * 缓存友好拼装：
     * system 只放固定人设；记忆 / 群聊 / 本轮提示 / 识图说明全部放进本轮 user，
     * 以便 DeepSeek 前缀缓存能命中 system + 历史轮次。
     * <p>
     * 主回复若开了 Agent Loop，请走 {@link #chatAgent}（联网等工具在本地执行）。
     *
     * @param imageUrls DeepSeek 可用的 image_url（https 或 data:）；非空时改用多模态 content
     */
    public String chat(
            List<ConversationMemory.Turn> history,
            String userText,
            String memoryBlock,
            String contextBlock,
            List<String> imageUrls) throws Exception {
        boolean vision = imageUrls != null && !imageUrls.isEmpty();
        String packedUser = packChatUserContent(memoryBlock, contextBlock, userText, vision, false);

        StringBuilder messages = new StringBuilder();
        messages.append('[');
        // 固定前缀：只含人设，跨请求可复用缓存
        messages.append("{\"role\":\"system\",\"content\":\"").append(JsonUtil.escape(config.effectiveSystemPrompt())).append("\"}");
        for (ConversationMemory.Turn turn : history) {
            messages.append(",{\"role\":\"").append(JsonUtil.escape(turn.role()))
                    .append("\",\"content\":\"").append(JsonUtil.escape(turn.content())).append("\"}");
        }
        if (vision) {
            messages.append(",{\"role\":\"user\",\"content\":").append(multimodalContentJson(packedUser, imageUrls)).append('}');
        } else {
            messages.append(",{\"role\":\"user\",\"content\":\"").append(JsonUtil.escape(packedUser)).append("\"}");
        }
        messages.append(']');

        String model = vision ? config.visionModel : config.model;
        String kind = vision ? "chat-vision" : "chat";
        return completion(model, messages.toString(), config.temperature, config.maxTokens, kind, null);
    }

    /**
     * 本地 Agent Loop：模型可多次 function-call → 本地执行工具 → 再请求，直到给出最终文本。
     * 联网搜索由工具 {@code web_search} 调百炼 Qwen，不在本请求挂服务端搜索工具。
     */
    public String chatAgent(
            List<ConversationMemory.Turn> history,
            String userText,
            String memoryBlock,
            String contextBlock,
            List<String> imageUrls,
            fishbot.agent.AgentTools tools,
            fishbot.agent.AgentTools.Ctx toolCtx) throws Exception {
        if (tools == null) {
            return chat(history, userText, memoryBlock, contextBlock, imageUrls);
        }
        tools.beginTurn();
        boolean vision = imageUrls != null && !imageUrls.isEmpty();
        String packedUser = packChatUserContent(memoryBlock, contextBlock, userText, vision, true);
        String toolsJson = tools.toolsJsonArray();

        StringBuilder messages = new StringBuilder();
        messages.append('[');
        messages.append("{\"role\":\"system\",\"content\":\"").append(JsonUtil.escape(config.effectiveSystemPrompt())).append("\"}");
        for (ConversationMemory.Turn turn : history) {
            messages.append(",{\"role\":\"").append(JsonUtil.escape(turn.role()))
                    .append("\",\"content\":\"").append(JsonUtil.escape(turn.content())).append("\"}");
        }
        if (vision) {
            messages.append(",{\"role\":\"user\",\"content\":").append(multimodalContentJson(packedUser, imageUrls)).append('}');
        } else {
            messages.append(",{\"role\":\"user\",\"content\":\"").append(JsonUtil.escape(packedUser)).append("\"}");
        }
        messages.append(']');

        String model = firstNonBlank(config.agentLoopModel, config.model);
        int maxSteps = Math.max(1, config.agentLoopMaxSteps);
        for (int step = 1; step <= maxSteps; step++) {
            CompletionTurn turn = completionTurn(
                    model,
                    messages.toString(),
                    config.temperature,
                    config.maxTokens,
                    step == 1 ? (vision ? "agent-vision" : "agent") : "agent-step-" + step,
                    toolsJson);
            if (turn.toolCalls().isEmpty()) {
                // 语音已发：允许空最终回复（不再跟文字气泡）
                if (turn.content().isBlank()) {
                    if (tools.voiceDelivered()) {
                        System.out.println("[大肥鱼] Agent Loop 结束：语音已发，无文字");
                        return "";
                    }
                    throw new IllegalStateException("Agent 返回空回复");
                }
                if (step > 1) {
                    System.out.println("[大肥鱼] Agent Loop 结束：共 " + step + " 步");
                }
                return turn.content().trim();
            }
            System.out.println("[大肥鱼] Agent Loop 第 " + step + " 步：调用 "
                    + turn.toolCalls().size() + " 个工具");
            // 追加 assistant（含 tool_calls）+ 各 tool 结果
            messages.setLength(messages.length() - 1); // 去掉 ]
            messages.append(',').append(assistantToolCallMessageJson(turn));
            boolean onlyVoiceTools = true;
            for (JsonUtil.ToolCall call : turn.toolCalls()) {
                String name = call.name() == null ? "" : call.name();
                if (!"speak".equals(name) && !"sing".equals(name)) {
                    onlyVoiceTools = false;
                }
                String result = tools.execute(call.name(), call.arguments(), toolCtx);
                messages.append(",{\"role\":\"tool\",\"tool_call_id\":\"")
                        .append(JsonUtil.escape(call.id()))
                        .append("\",\"content\":\"")
                        .append(JsonUtil.escape(truncate(result, 6000)))
                        .append("\"}");
            }
            messages.append(']');
            // 本步只有 speak/sing 且已成功发出 → 不再要模型跟一句文字
            if (onlyVoiceTools && tools.voiceDelivered()) {
                System.out.println("[大肥鱼] Agent Loop 结束：语音已发，跳过文字（共 " + step + " 步）");
                return "";
            }
        }
        throw new IllegalStateException("Agent 超过最大步数 " + maxSteps + "，未给出最终回复");
    }

    private static String assistantToolCallMessageJson(CompletionTurn turn) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"role\":\"assistant\",");
        if (turn.content() != null && !turn.content().isBlank()) {
            sb.append("\"content\":\"").append(JsonUtil.escape(turn.content())).append("\",");
        } else {
            sb.append("\"content\":null,");
        }
        sb.append("\"tool_calls\":[");
        for (int i = 0; i < turn.toolCalls().size(); i++) {
            JsonUtil.ToolCall c = turn.toolCalls().get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"id\":\"").append(JsonUtil.escape(c.id())).append("\",")
                    .append("\"type\":\"function\",")
                    .append("\"function\":{\"name\":\"").append(JsonUtil.escape(c.name())).append("\",")
                    .append("\"arguments\":\"")
                    .append(JsonUtil.escape(c.arguments() == null ? "{}" : c.arguments()))
                    .append("\"}}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b == null ? "" : b;
    }

    private record CompletionTurn(String content, List<JsonUtil.ToolCall> toolCalls) {
    }

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter NOW_FMT =
            DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE HH:mm:ss", Locale.CHINA);

    /**
     * 把易变内容拼到本轮 user，保持 system 稳定。
     * 顺序：群聊记录（尾插前缀）→ 记忆 → 视觉说明 → 本轮话 → 当前时间，
     * 便于群聊块尽量走前缀命中；时间放末尾，约十几 token，问几点不必瞎编或乱搜。
     */
    private static String packChatUserContent(
            String memoryBlock, String contextBlock, String userText, boolean vision, boolean agentMode) {
        StringBuilder sb = new StringBuilder();
        if (contextBlock != null && !contextBlock.isBlank()) {
            sb.append(contextBlock.trim()).append("\n\n");
        }
        if (memoryBlock != null && !memoryBlock.isBlank()) {
            sb.append(memoryBlock.trim()).append("\n\n");
        }
        if (vision) {
            sb.append(PromptTexts.get(
                    "chat-vision",
                    "【视觉】用户发来了图片/表情包，请结合图像内容用人设回复；看不清就老实说看不清，不要编造图里没有的细节。"))
                    .append("\n\n");
        }
        if (agentMode) {
            sb.append(PromptTexts.get(
                    "chat-tools",
                    "【工具】需要查资料、读网页、记长期事实、设提醒、发语音(speak)或唱歌(sing)时，先调用提供的工具，再用人设口吻给出最终回答。"))
                    .append("\n\n");
        }
        sb.append(userText == null ? "" : userText);
        sb.append("\n\n【当前时间】").append(nowBeijing())
                .append("（回答几点/几号/今天以此时钟为准，不必为报时去联网）");
        return sb.toString().trim();
    }

    static String nowBeijing() {
        return ZonedDateTime.now(BEIJING).format(NOW_FMT);
    }

    /**
     * 活跃期内的插话裁判：只让模型输出 YES/NO。
     * system 文案固定，owner/active 塞进 user，避免每条请求切碎前缀缓存。
     */
    public boolean shouldInterject(String contextBlock, String latestText, boolean owner, boolean active)
            throws Exception {
        String system = PromptTexts.get("interject-system", """
                你是 QQ 群里的机器人「大肥鱼」。下面是最近的群聊，最后一条是刚出现的新消息。
                判断这条新消息要不要让它接一句。只输出 YES 或 NO。""");
        StringBuilder user = new StringBuilder();
        user.append("【附加条件】");
        if (owner) {
            user.append("发言人是主人。");
        } else {
            user.append("发言人不是主人。");
        }
        if (active) {
            user.append("当前处于活跃期。");
        } else {
            user.append("当前非活跃期。");
        }
        user.append('\n');
        if (contextBlock != null && !contextBlock.isBlank()) {
            user.append(contextBlock.trim()).append('\n');
        }
        user.append("【最新消息】\n").append(latestText == null ? "" : latestText);
        // flash 会先写 reasoning：max_tokens 太小会被 length 截断，content 变空
        String content = completion(
                config.model,
                "[{\"role\":\"system\",\"content\":\"" + JsonUtil.escape(system)
                        + "\"},{\"role\":\"user\",\"content\":\"" + JsonUtil.escape(user.toString()) + "\"}]",
                0.0,
                64,
                "interject");
        return parseYesNo(content);
    }

    /** 从正文或 reasoning 里取最后一次 YES/NO（忽略大小写）。 */
    static boolean parseYesNo(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\b(YES|NO)\\b", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(raw);
        String last = null;
        while (m.find()) {
            last = m.group(1);
        }
        if (last != null) {
            return last.equalsIgnoreCase("YES");
        }
        String u = raw.trim().toUpperCase(java.util.Locale.ROOT);
        return u.startsWith("YES") || u.startsWith("是");
    }

    /**
     * 普通用户对话后抽长期事实。
     * 行协议（不用 JSON）：{@code NONE} 或最多 2 行 {@code FACT:…}，避免手写解析翻车。
     */
    public List<String> extractFacts(String userText, String assistantText, List<String> existingFacts) throws Exception {
        StringBuilder existing = new StringBuilder();
        if (existingFacts != null) {
            for (String f : existingFacts) {
                existing.append("- ").append(f).append('\n');
            }
        }
        String system = PromptTexts.get("extract-facts-system",
                "你是严格的记忆抽取器。只在有值得永久保存的稳定事实时输出 FACT:… 或 NONE。");
        String user = "【已有记忆】\n"
                + (existing.isEmpty() ? "（无）\n" : existing)
                + "\n【用户原话】\n" + userText
                + "\n【助手回复】\n" + assistantText
                + "\n" + PromptTexts.get("extract-facts-emphasize",
                "【再次强调】只输出 NONE 或 FACT:…；称呼必须带具体名字/昵称。");
        String content = completion(
                config.model,
                "[{\"role\":\"system\",\"content\":\"" + JsonUtil.escape(system)
                        + "\"},{\"role\":\"user\",\"content\":\"" + JsonUtil.escape(user) + "\"}]",
                0.0,
                220,
                "extract");
        return LongTermMemory.parseFactListStrict(content, 2);
    }

    /**
     * 主人发言专用：可把事实写到其他人名下。
     * 协议：TO:&lt;qq|self&gt; + FACT:内容（最多 2 组）；targetUserId==0 表示主人自己。
     */
    public List<LongTermMemory.TargetedFact> extractOwnerFacts(
            String userText,
            String assistantText,
            List<String> existingFacts,
            String rosterBlock,
            Set<Long> allowedUserIds) throws Exception {
        StringBuilder existing = new StringBuilder();
        if (existingFacts != null) {
            for (String f : existingFacts) {
                existing.append("- ").append(f).append('\n');
            }
        }
        String system = PromptTexts.get("extract-owner-facts-system",
                "你是严格的记忆抽取器。当前发言人是主人，输出 TO:/FACT: 或 NONE。");
        String user = "【已有记忆】\n"
                + (existing.isEmpty() ? "（无）\n" : existing)
                + "\n【群成员名册】（TO 只能用这里的 qq 或 self）\n"
                + (rosterBlock == null || rosterBlock.isBlank() ? "（暂无）\n" : rosterBlock + "\n")
                + "\n【用户原话】\n" + userText
                + "\n【助手回复】\n" + assistantText;
        String content = completion(
                config.model,
                "[{\"role\":\"system\",\"content\":\"" + JsonUtil.escape(system)
                        + "\"},{\"role\":\"user\",\"content\":\"" + JsonUtil.escape(user) + "\"}]",
                0.0,
                320,
                "owner-extract");
        return LongTermMemory.parseTargetedFacts(content, allowedUserIds);
    }

    /**
     * 把一段多轮对话压成短摘要，供尾插满额后重置前缀缓存。
     * 失败或空输入返回空串。
     */
    public String compressConversation(List<ConversationMemory.Turn> turns) throws Exception {
        if (turns == null || turns.isEmpty()) {
            return "";
        }
        StringBuilder listed = new StringBuilder();
        int n = 0;
        for (ConversationMemory.Turn t : turns) {
            if (t == null || t.content() == null || t.content().isBlank()) {
                continue;
            }
            n++;
            String role = "assistant".equalsIgnoreCase(t.role()) ? "助手" : "用户";
            listed.append(n).append(". [").append(role).append("] ")
                    .append(truncate(t.content().trim(), 400)).append('\n');
        }
        if (n == 0) {
            return "";
        }
        String system = PromptTexts.get("compress-conversation-system",
                "你是对话摘要器。把多轮 QQ 聊天压成短摘要，控制在 400 字以内。");
        String user = "【对话条数】" + n + "\n【待压缩对话】\n" + listed;
        String content = completion(
                config.model,
                "[{\"role\":\"system\",\"content\":\"" + JsonUtil.escape(system)
                        + "\"},{\"role\":\"user\",\"content\":\"" + JsonUtil.escape(user) + "\"}]",
                0.0,
                500,
                "history-compress");
        return content == null ? "" : content.trim();
    }

    /** 压缩群聊缓冲（尾插满额时调用）。 */
    public String compressGroupChat(List<GroupChatContext.Message> messages) throws Exception {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder listed = new StringBuilder();
        int n = 0;
        for (GroupChatContext.Message m : messages) {
            if (m == null || m.text() == null || m.text().isBlank()) {
                continue;
            }
            n++;
            String who = m.sender() == null || m.sender().isBlank()
                    ? String.valueOf(m.userId())
                    : m.sender();
            listed.append(n).append(". ").append(who).append("：")
                    .append(truncate(m.text().trim(), 200)).append('\n');
        }
        if (n == 0) {
            return "";
        }
        String system = PromptTexts.get("compress-group-system",
                "你是群聊摘要器。把 QQ 群多条聊天压成短摘要，控制在 400 字以内。");
        String user = "【消息条数】" + n + "\n【待压缩群聊】\n" + listed;
        String content = completion(
                config.model,
                "[{\"role\":\"system\",\"content\":\"" + JsonUtil.escape(system)
                        + "\"},{\"role\":\"user\",\"content\":\"" + JsonUtil.escape(user) + "\"}]",
                0.0,
                500,
                "group-compress");
        return content == null ? "" : content.trim();
    }

    private static String multimodalContentJson(String text, List<String> imageUrls) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        String prompt = (text == null || text.isBlank())
                ? "（用户发来了图片/表情，请看看并按人设回复）"
                : text;
        sb.append("{\"type\":\"text\",\"text\":\"").append(JsonUtil.escape(prompt)).append("\"}");
        for (String url : imageUrls) {
            sb.append(",{\"type\":\"image_url\",\"image_url\":{\"url\":\"")
                    .append(JsonUtil.escape(url))
                    .append("\",\"detail\":\"")
                    .append("auto")
                    .append("\"}}");
        }
        sb.append(']');
        return sb.toString();
    }

    private String completion(
            String model, String messagesJsonArray, double temperature, int maxTokens, String kind)
            throws Exception {
        return completion(model, messagesJsonArray, temperature, maxTokens, kind, null);
    }

    private String completion(
            String model,
            String messagesJsonArray,
            double temperature,
            int maxTokens,
            String kind,
            String functionToolsJson) throws Exception {
        CompletionTurn turn = completionTurn(
                model, messagesJsonArray, temperature, maxTokens, kind, functionToolsJson);
        if (turn.content().isBlank()) {
            throw new IllegalStateException("DeepSeek 返回空 content");
        }
        return turn.content().trim();
    }

    /** @param functionToolsJson 本地 Agent 的 tools JSON 数组；非空时启用 function calling */
    private CompletionTurn completionTurn(
            String model,
            String messagesJsonArray,
            double temperature,
            int maxTokens,
            String kind,
            String functionToolsJson) throws Exception {
        boolean hasFunctions = functionToolsJson != null && !functionToolsJson.isBlank();
        StringBuilder body = new StringBuilder();
        body.append('{')
                .append("\"model\":\"").append(JsonUtil.escape(model)).append("\",")
                .append("\"messages\":").append(messagesJsonArray).append(',')
                .append("\"temperature\":").append(temperature).append(',')
                .append("\"max_tokens\":").append(maxTokens).append(',')
                .append("\"stream\":false");
        if (hasFunctions) {
            body.append(",\"tools\":").append(functionToolsJson);
            body.append(",\"tool_choice\":\"auto\"");
        }
        body.append('}');

        int timeoutSec = Math.max(config.timeoutSeconds, config.visionDownloadTimeoutSeconds + 30);
        if (hasFunctions) {
            timeoutSec = Math.max(timeoutSec, config.searchTimeoutSeconds);
        }
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(config.baseUrl + "/chat/completions"))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Authorization", "Bearer " + config.apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();

        try {
            // 空闲过久后 keep-alive 连接常被中间网络掐掉，首次 Connection reset 后自动重试
            HttpResponse<String> response = sendWithIdleRetry(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                reportMonitor(kind, model, messagesJsonArray, "", response.body(), true);
                throw new IllegalStateException("DeepSeek HTTP " + response.statusCode() + ": " + truncate(response.body(), 400));
            }

            String content = JsonUtil.extractAssistantContent(response.body());
            List<JsonUtil.ToolCall> toolCalls = hasFunctions
                    ? JsonUtil.extractToolCalls(response.body())
                    : List.of();
            if (content.isBlank() && toolCalls.isEmpty()) {
                reportMonitor(kind, model, messagesJsonArray, "", response.body(), true);
                throw new IllegalStateException("DeepSeek 返回空 content：" + truncate(response.body(), 400));
            }
            String answer = content == null ? "" : content.trim();
            String preview = toolCalls.isEmpty()
                    ? answer
                    : answer + "\n[tool_calls x" + toolCalls.size() + "]";
            reportMonitor(kind, model, messagesJsonArray, preview, response.body(), false);
            return new CompletionTurn(answer, toolCalls);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            reportMonitor(kind, model, messagesJsonArray, "", String.valueOf(e), true);
            throw e;
        }
    }

    /**
     * 空闲后复用已失效的 keep-alive 连接会 Connection reset；仅对「尚未拿到响应」的瞬时网络错误重试。
     */
    private HttpResponse<String> sendWithIdleRetry(HttpRequest request) throws Exception {
        final int maxAttempts = 3;
        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return http.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                last = e;
                if (attempt >= maxAttempts || !isTransientDisconnect(e)) {
                    throw e;
                }
                System.out.println("[大肥鱼] DeepSeek 连接中断，自动重试 "
                        + attempt + "/" + (maxAttempts - 1) + "：" + rootCauseMessage(e));
                try {
                    Thread.sleep(150L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last != null ? last : new IOException("DeepSeek 请求失败");
    }

    private static boolean isTransientDisconnect(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String name = t.getClass().getName();
            String msg = t.getMessage() == null ? "" : t.getMessage().toLowerCase(Locale.ROOT);
            if (t instanceof java.net.SocketException
                    || t instanceof java.net.http.HttpConnectTimeoutException
                    || name.contains("ClosedChannel")
                    || msg.contains("connection reset")
                    || msg.contains("broken pipe")
                    || msg.contains("connection abort")
                    || msg.contains("remote host terminated")) {
                return true;
            }
        }
        return false;
    }

    private static String rootCauseMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName() : m;
    }

    private void reportMonitor(
            String kind,
            String model,
            String messagesJsonArray,
            String reply,
            String responseBody,
            boolean error) {
        monitor.report(
                "deepseek",
                kind,
                model,
                previewPrompt(messagesJsonArray),
                reply,
                responseBody,
                error);
    }

    private static String previewPrompt(String messagesJsonArray) {
        if (messagesJsonArray == null) {
            return "";
        }
        // 去掉过长转义噪声，保留可读片段；内嵌 base64 图替换成占位，避免撑爆监控库
        String plain = messagesJsonArray
                .replace("\\n", "\n")
                .replace("\\\"", "\"")
                .replace("\\t", "\t")
                .replaceAll("data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=\\r\\n]+", "[image]");
        return truncate(plain, 6000);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
