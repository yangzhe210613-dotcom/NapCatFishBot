package fishbot.agent;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fishbot.llm.DeepSeekClient;
import fishbot.media.ImageResolver;
import fishbot.media.MediaParser;
import fishbot.memory.ConversationMemory;
import fishbot.memory.GroupChatContext;
import fishbot.memory.LongTermMemory;
import fishbot.monitor.MonitorClient;
import fishbot.onebot.OneBotClient;
import fishbot.schedule.Reminder;
import fishbot.schedule.ReminderService;
import fishbot.speech.DoubaoAsrClient;
import fishbot.speech.DoubaoS2sClient;
import fishbot.speech.DoubaoTtsClient;
import fishbot.speech.VoiceResolver;
import fishbot.util.JsonUtil;
import fishbot.util.PromptTexts;

/**
 * 智能体核心：一条 QQ 消息从「要不要回」到「怎么回」。
 *
 * <h2>读代码建议顺序</h2>
 * <ol>
 *   <li>{@link #maybeReply} — 群触发三层：@/叫名 → 活跃窗判定 → 本地概率插话</li>
 *   <li>本地口令（记住/忘掉/删除记忆编号/提醒）优先拦截，不打主对话模型</li>
 *   <li>主回复走 {@link fishbot.llm.DeepSeekClient#chat} 或 {@code chatAgent}（工具循环）</li>
 *   <li>语音：ASR 听 →（可选）TTS/S2S/RVC 唱说，经 {@link AgentTools}</li>
 * </ol>
 *
 * <p>线程：{@code workers} 跑模型调用；{@code memoryWorkers} 跑压缩/抽取/历史回填，避免堵回复。</p>
 */
public final class FishAgent {

    private static final Pattern CQ_CODE = Pattern.compile("\\[CQ:[^\\]]*]");
    private static final Pattern CQ_AT_QQ = Pattern.compile("\\[CQ:at,qq=(\\d+)\\]");
    private static final Pattern REMEMBER_CMD = Pattern.compile("^(?:记住|记得)[:：\\s]*(.+)$", Pattern.DOTALL);
    private static final Pattern FORGET_CMD = Pattern.compile("^(?:忘掉|忘记)[:：\\s]*(.+)$", Pattern.DOTALL);
    private static final Pattern OWNER_REMEMBER_NAMED =
            Pattern.compile("^(?:记住|记得)[:：\\s]*(.{1,24}?)[:：]\\s*(.+)$", Pattern.DOTALL);
    private static final Pattern OWNER_FORGET_NAMED =
            Pattern.compile("^(?:忘掉|忘记)[:：\\s]*(.{1,24}?)[:：的]\\s*(.+)$", Pattern.DOTALL);
    private static final Pattern OWNER_LIST_NAMED =
            Pattern.compile("^(?:你记得(.{1,24}?)什么|(.{1,24}?)的小本本|(.{1,24}?)记得什么)$");
    /** 「展示杨哲记忆」等（必须带展示/查看…前缀）。 */
    private static final Pattern SHOW_OTHER_MEMORY =
            Pattern.compile("^(?:展示|查看|看看|翻翻)(?:一下)?(.{1,24}?)(?:的)?(?:记忆|小本本)$");
    /** 「删除记忆1」「删掉记忆 2」按小本本序号删。 */
    private static final Pattern DELETE_MEMORY_BY_ID =
            Pattern.compile("^(?:删除|删掉|忘掉)记忆\\s*[#＃号]?\\s*(\\d+)\\s*$");
    private static String memoryFullHint() {
        return PromptTexts.get("memory-full-hint", "当前记忆已达上限，请联系主人整理哦");
    }

    private final AgentConfig config;
    private final DeepSeekClient client;
    private final ConversationMemory shortMemory;
    private final LongTermMemory longMemory;
    private final GroupChatContext groupContext;
    private final OneBotClient oneBot;
    private final ImageResolver imageResolver;
    private final ReminderService reminders;
    private final AgentTools agentTools;
    private final DoubaoAsrClient asrClient;
    private final DoubaoTtsClient ttsClient;
    private final DoubaoS2sClient s2sClient;
    private final VoiceResolver voiceResolver;
    /** 主回复线程池（DeepSeek / Agent Loop）；容量小，避免并发打爆额度。 */
    private final ExecutorService workers = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "fish-agent");
        t.setDaemon(true);
        return t;
    });
    /** 记忆压缩、自动抽取、历史回填 —— 与主回复解耦。 */
    private final ExecutorService memoryWorkers = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "fish-memory");
        t.setDaemon(true);
        return t;
    });
    /** 同一会话串行处理，避免两条消息交叉写短期记忆。 */
    private final Map<String, Object> sessionLocks = new ConcurrentHashMap<>();
    /** 各会话上次回复时间，用于冷却。 */
    private final Map<String, Long> lastReplyAt = new ConcurrentHashMap<>();
    /** 群 → 活跃截止时间戳；活跃期内才用模型判定要不要插话。 */
    private final Map<Long, Long> activeUntil = new ConcurrentHashMap<>();
    /** 该群当前活跃期的延长时长（@ 进 3 分钟，概率插话进 30 秒）。 */
    private final Map<Long, Long> activeExtendMs = new ConcurrentHashMap<>();
    private final Set<Long> backfillInFlight = ConcurrentHashMap.newKeySet();
    private final BiConsumer<String, String> logger;
    /** 群内近期图片（CQ url/file），供「上面的图/这题」跨消息识图；不落盘。 */
    private final Map<Long, Deque<RecentImage>> recentImages = new ConcurrentHashMap<>();
    /** 「上面的图」可引用的时效；太短会导致隔一两分钟再问就变成“看不见”。 */
    private static final long RECENT_IMAGE_TTL_MS = 10 * 60_000L;

    private record RecentImage(long ts, long userId, String ref) {
    }

    public FishAgent(AgentConfig config, OneBotClient oneBot, BiConsumer<String, String> logger) {
        this.config = config;
        this.oneBot = oneBot;
        this.client = new DeepSeekClient(config);
        this.shortMemory = new ConversationMemory(config.historyLimit);
        this.longMemory = new LongTermMemory(config.memoryDir, config.memoryMaxFacts);
        this.groupContext = new GroupChatContext(config.groupContextLimit, config.groupContextDir);
        this.imageResolver = new ImageResolver(config, oneBot, logger);
        this.logger = logger;
        this.reminders = config.reminderEnabled
                ? new ReminderService(
                        config.reminderDir,
                        config.reminderMaxPerUser,
                        config.reminderMaxDelayMs,
                        oneBot,
                        logger)
                : null;
        HttpClient speechHttp = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        MonitorClient speechMonitor = config.monitorEnabled
                ? new MonitorClient(config, speechHttp)
                : null;
        if (config.speechAsrReady()) {
            this.asrClient = new DoubaoAsrClient(config, speechHttp, speechMonitor, logger);
            this.voiceResolver = new VoiceResolver(config, oneBot, speechHttp, logger);
            this.ttsClient = config.speechTtsReady()
                    ? new DoubaoTtsClient(config, speechHttp, speechMonitor, logger)
                    : null;
        } else {
            this.asrClient = null;
            this.voiceResolver = null;
            this.ttsClient = null;
        }
        this.s2sClient = config.speechS2sReady()
                ? new DoubaoS2sClient(config, speechHttp, speechMonitor, logger)
                : null;
        if (!groupContext.knownGroupIds().isEmpty()) {
            log("info", "已从磁盘恢复群语境：" + groupContext.knownGroupIds().size() + " 个群 → "
                    + config.groupContextDir);
        }
        this.agentTools = config.agentLoopEnabled
                ? new AgentTools(config, longMemory, reminders, logger, ttsClient, s2sClient, oneBot)
                : null;
        if (reminders != null) {
            log("info", "定时提醒：开｜目录 " + config.reminderDir);
        }
        if (config.agentLoopEnabled) {
            log("info", "Agent Loop：开｜模型 " + config.agentLoopModel
                    + "｜最多 " + config.agentLoopMaxSteps + " 步"
                    + (config.searchEnabled ? "｜搜索 Qwen/" + config.searchModel : ""));
        } else if (config.searchEnabled) {
            log("warn", "search.enabled 但未开 agentLoop，联网工具不会被调用");
        }
        if (config.speechAsrReady()) {
            String ttsInfo;
            if (!config.speechTtsReady()) {
                ttsInfo = "｜TTS 关（未配置 voiceId）";
            } else {
                ttsInfo = "｜TTS " + config.speechTtsModel + "｜voice=" + config.speechVoiceId
                        + (config.speechCloneVoice()
                                ? "（复刻，失败时回退 " + config.resolvedTtsResourceId() + "）"
                                : "");
            }
            String s2sInfo = config.speechS2sReady()
                    ? "｜S2S " + config.speechS2sModel
                    + (config.speechS2sEnableMusic ? "+music" : "")
                    + "｜" + config.speechS2sSpeaker
                    + "｜唱cap默认" + config.speechS2sDefaultMaxAudioSeconds
                    + "/" + config.speechS2sMaxAudioSeconds + "s"
                    : "";
            String rvcInfo;
            if (config.rvcReady()) {
                if (config.rvcRemote()) {
                    int n = config.rvcRemoteUrls.size();
                    rvcInfo = n > 1
                            ? "｜RVC remote｜" + n + " 地址｜优先 " + config.rvcRemoteUrl
                            : "｜RVC remote｜" + config.rvcRemoteUrl;
                } else {
                    rvcInfo = "｜RVC local｜" + config.rvcPthPath.getFileName();
                }
            } else {
                rvcInfo = config.rvcEnabled ? "｜RVC 配置不完整" : "";
            }
            log("info", "听说：ASR 开｜" + config.speechAsrResourceId + ttsInfo + s2sInfo + rvcInfo);
            if (config.rvcEnabled && !config.rvcReady()) {
                if (config.rvcRemote()) {
                    log("warn", "rvc.enabled + mode=remote 但 remoteUrl/remoteUrls 为空");
                } else {
                    log("warn", "rvc.enabled 但路径/模型未就绪："
                            + " python=" + config.rvcPythonPath
                            + " workDir=" + config.rvcWorkDir
                            + " pth=" + config.rvcPthPath
                            + " index=" + config.rvcIndexPath);
                }
            }
        } else if (config.speechEnabled) {
            String diag = fishbot.speech.SpeechAuth.diagnose(config);
            log("warn", diag.isBlank()
                    ? "speech.enabled 但鉴权不可用"
                    : diag);
        }
    }

    /** 连上 NapCat 后，对已知群异步拉历史，补全重启空窗。 */
    public void onConnected() {
        if (reminders != null) {
            reminders.start();
        }
        if (!config.historyBackfill || oneBot == null) {
            return;
        }
        memoryWorkers.execute(() -> {
            for (Long groupId : groupContext.knownGroupIds()) {
                try {
                    backfillGroupHistory(groupId, 0L);
                } catch (Exception e) {
                    log("warn", "群 " + groupId + " 历史回填失败：" + rootMessage(e));
                }
            }
        });
    }

    /**
     * 一条收信的扁平视图（从 OneBot JSON 抽出）。
     * {@code groupId==0} 表示私聊；{@code rawMessage} 含 CQ 码原文。
     */
    public record Incoming(
            long selfId,
            long groupId,
            long userId,
            String senderName,
            String rawMessage) {
    }

    /**
     * 处理一条收信（入口）。
     *
     * <ol>
     *   <li>群消息先写入 {@link fishbot.memory.GroupChatContext}（无论回不回）</li>
     *   <li>被 @ / 叫名字 → 必回，并开活跃窗（默认约 3 分钟）</li>
     *   <li>活跃期内其它消息 → 调短模型判定是否插话；答了会刷新活跃计时</li>
     *   <li>非活跃 → 不调判定 API，只按本地概率插话；成功则进短活跃窗（默认约 30 秒）</li>
     * </ol>
     *
     * @param onReply 成功要发时回调 {@code (是否群聊, 文本)}；语音可能已由工具侧直接发出
     */
    public void maybeReply(Incoming msg, BiConsumer<Boolean, String> onReply) {
        boolean group = msg.groupId() > 0;
        if (!group && !config.replyPrivate) {
            return;
        }

        String raw = msg.rawMessage() == null ? "" : msg.rawMessage().trim();
        if (raw.isEmpty()) {
            return;
        }

        boolean mentioned = group && isMentioned(msg.selfId(), raw);
        boolean nameHit = group && containsName(raw);
        MediaParser.Parsed media = MediaParser.parse(raw);
        String cleaned = prepareUserText(msg.selfId(), raw);
        boolean emptyBody = cleaned.isBlank();
        if (emptyBody && media.hasAnyMedia()) {
            cleaned = media.textHint().isBlank()
                    ? (media.hasVoice() ? "（发来了语音）" : "（发来了图片/表情）")
                    : media.textHint();
            emptyBody = false;
        }
        // 记下本条图，供后续「上面的图」引用；识图本身仍由程序附带，不是 Loop 工具
        if (group && media.hasVision()) {
            rememberImages(msg.groupId(), msg.userId(), media.imageRefs());
        }
        if (emptyBody) {
            if (mentioned) {
                cleaned = "（有人在群里@了你，但没说话）";
            } else if (!group) {
                return;
            }
        }

        long now = System.currentTimeMillis();
        boolean owner = config.isOwner(msg.userId());
        String userMemKey = LongTermMemory.userKey(msg.userId());
        String session = sessionKey(msg);

        // 群聊上下文：所有群消息都记录，哪怕这条不回复（尾插全量；插话判定仍只用最近若干条）
        String contextBlock = "";
        final String turnHint;
        final String judgeContext;
        if (group) {
            maybeBackfillAsync(msg.groupId(), msg.selfId());
            String contextText = emptyBody && !mentioned ? "[非文本消息]" : cleaned;
            groupContext.add(msg.groupId(), msg.userId(), displayName(msg), contextText,
                    mentioned || nameHit);
            if (groupContext.needsCompress(msg.groupId())) {
                memoryWorkers.execute(() -> maybeCompressGroupContext(msg.groupId()));
            }
            // 插话判定用更短窗口，单独省 token（与主 Prompt 尾插全量分离）
            int judgeLimit = Math.min(20, Math.max(1, config.groupContextPromptLimit));
            judgeContext = groupContext.format(msg.groupId(), judgeLimit);
        } else {
            judgeContext = "";
        }

        boolean direct = isDirectReply(group, mentioned, nameHit);
        if (group && "private_only".equals(config.triggerMode)) {
            return;
        }

        // —— 定时提醒：优先于 LLM，避免只口头答应却没真正计时 ——
        String reminderText = stripLeadingBotNames(cleaned);
        if (handleReminderCommands(msg, raw, reminderText, group, direct, nameHit, mentioned, session, onReply)) {
            return;
        }

        if (group && direct) {
            enterActive(msg.groupId(), config.activeWindowMs);
            turnHint = joinBlocks(
                    PromptTexts.get("turn-hint-direct", "【本轮提示】有人叫到了你，直接回应对方。"),
                    PromptTexts.get("turn-session-isolation",
                            "【会话隔离】本轮是群聊：看不到私聊记录；须遵守【主人交代的规矩】，但星座等隐私档案不要对群友说。"));
        } else if (group) {
            turnHint = joinBlocks(
                    PromptTexts.get("turn-hint-indirect",
                            "【本轮提示】这条消息没有直接叫你。只有上下文明确在对你说话时才接。"),
                    PromptTexts.get("turn-session-isolation",
                            "【会话隔离】本轮是群聊：看不到私聊记录；须遵守【主人交代的规矩】，但星座等隐私档案不要对群友说。"));
        } else {
            turnHint = "";
        }
        if (group) {
            contextBlock = joinBlocks(
                    groupContext.formatForChat(msg.groupId(), msg.selfId()), turnHint);
        }
        boolean active = group && isActive(msg.groupId(), now);

        // 语音：仅私聊 / 直接叫到 / 活跃期才 ASR；非活跃语音只记语境
        if (media.hasVoice() && config.speechAsrReady() && group && !direct && !active) {
            log("info", "非活跃语音，跳过 ASR");
            return;
        }

        // —— 记忆指令：一般要叫到机器人才处理；主人的代记指令即使没 @ 也认 ——
        boolean allowMemoryCmd = direct || (owner && looksLikeOwnerMemoryAdmin(cleaned, raw, msg));
        if (allowMemoryCmd
                && handleMemoryCommands(msg, cleaned, raw, group, userMemKey, owner, session, onReply)) {
            return;
        }

        boolean interjection = group && !direct;
        boolean fromProbability = false;
        // 非活跃：不调 API 判定，只按本地概率；未命中则直接结束（省 token）
        if (interjection && !active) {
            if (emptyBody || config.interjectProbability <= 0) {
                return;
            }
            if (ThreadLocalRandom.current().nextDouble() >= config.interjectProbability) {
                log("info", "非活跃插话：未命中概率("
                        + Math.round(config.interjectProbability * 100) + "%)，跳过");
                return;
            }
            fromProbability = true;
            log("info", "非活跃插话：命中概率，准备插话");
        }

        String scene = group ? "群聊" : "私聊";
        String role = owner ? "主人" : "其他人";
        String sender = displayName(msg);
        String memoryBlock = buildMemoryBlock(msg, owner);
        String context = contextBlock;
        List<String> imageRefs = media.imageRefs();
        boolean probabilityHit = fromProbability;
        boolean needAsr = media.hasVoice() && config.speechAsrReady()
                && (!group || direct || active);
        final String cleanedSeed = cleaned;

        workers.execute(() -> {
            // 同一个群/私聊串行处理：消息会排队，不会因为正在生成上一句就被丢掉
            synchronized (sessionLock(session)) {
                try {
                    String latest = cleanedSeed;
                    if (needAsr) {
                        String heard = transcribeVoice(media);
                        if (heard != null && !heard.isBlank()) {
                            latest = mergeVoiceTranscript(cleanedSeed, heard);
                            log("info", "语音转写：" + previewText(latest, 80));
                        } else {
                            log("warn", "语音转写为空，按原文本继续");
                        }
                    }
                    String userPayload = config.userMessageTemplate
                            .replace("{scene}", scene)
                            .replace("{role}", role)
                            .replace("{sender}", sender)
                            .replace("{text}", latest)
                            .replace("{user_id}", String.valueOf(msg.userId()))
                            .replace("{group_id}", String.valueOf(msg.groupId()));

                    if (!interjection && inReplyCooldown(session)) {
                        log("info", "回复冷却中，跳过：" + session);
                        return;
                    }
                    if (interjection) {
                        if (active) {
                            boolean yes;
                            // 活跃期：图+实质文字（如「这个会做吗」）直接接，不走严格插话判定
                            String hint = media.textHint() == null ? "" : media.textHint().trim();
                            boolean imageAsk = media.hasVision()
                                    && latest != null
                                    && !latest.isBlank()
                                    && !latest.equals("（发来了图片/表情）")
                                    && !latest.equals("（发来了语音）")
                                    && !(hint.equals(latest) || hint.equals("[图片]")
                                    || hint.equals("[表情包]") || hint.equals("[语音]"));
                            boolean voiceAsk = media.hasVoice()
                                    && latest != null
                                    && !latest.isBlank()
                                    && !latest.equals("（发来了语音）")
                                    && !latest.equals("[语音]");
                            if (imageAsk) {
                                yes = true;
                                log("info", "活跃插话：带图提问，直接接话");
                            } else if (voiceAsk) {
                                yes = true;
                                log("info", "活跃插话：语音转写，直接接话");
                            } else {
                                try {
                                    yes = client.shouldInterject(judgeContext, latest, owner, true);
                                } catch (Exception e) {
                                    log("warn", "插话判定失败，跳过：" + rootMessage(e));
                                    return;
                                }
                            }
                            if (!yes) {
                                log("info", "活跃插话判定：NO，不插话");
                                return;
                            }
                            log("info", "活跃插话判定：YES，插话");
                        }
                        // 非活跃已在外层命中概率；此处只做冷却检查
                        if (inReplyCooldown(session)) {
                            log("info", "插话通过，但回复冷却中，跳过");
                            return;
                        }
                        long cooldown = active
                                ? config.activeInterjectCooldownMs
                                : config.interjectCooldownMs;
                        Long lastBot = lastReplyAt.get(session);
                        if (lastBot != null && cooldown > 0
                                && System.currentTimeMillis() - lastBot < cooldown) {
                            log("info", "插话通过，但插话冷却中，跳过");
                            return;
                        }
                    }
                    List<String> visionUrls = List.of();
                    if (config.visionEnabled) {
                        List<String> refs = new ArrayList<>();
                        if (imageRefs != null) {
                            refs.addAll(imageRefs);
                        }
                        // 本条没图，但话里在指「上面的图/这题」→ 带上近期图片走 flash
                        if (refs.isEmpty() && group && refersToPriorImage(latest)) {
                            refs.addAll(recallImages(msg.groupId(), msg.userId(), config.visionMaxImages));
                            if (!refs.isEmpty()) {
                                log("info", "引用近期图片识图：" + refs.size() + " 张");
                            } else {
                                log("warn", "话里在指图，但近期缓存里没有可用图片（可能已超过 "
                                        + (RECENT_IMAGE_TTL_MS / 1000) + " 秒）");
                            }
                        }
                        if (!refs.isEmpty()) {
                            visionUrls = imageResolver.resolveForVision(refs);
                            if (!visionUrls.isEmpty()) {
                                log("info", "识图：" + visionUrls.size() + " 张（模型 "
                                        + config.visionModel + "）");
                            } else {
                                log("warn", "消息含图片但未能解析出可用地址，将仅按文字回复");
                            }
                        }
                    }
                    String chatContext = context;
                    if (group) {
                        maybeCompressGroupContext(msg.groupId());
                        chatContext = joinBlocks(
                                groupContext.formatForChat(msg.groupId(), msg.selfId()), turnHint);
                    }
                    List<ConversationMemory.Turn> history = shortMemory.snapshot(session);
                    String answer;
                    if (agentTools != null) {
                        answer = client.chatAgent(
                                history,
                                userPayload,
                                memoryBlock,
                                chatContext,
                                visionUrls,
                                agentTools,
                                new AgentTools.Ctx(
                                        msg.groupId(),
                                        msg.userId(),
                                        displayName(msg),
                                        owner,
                                        userMemKey));
                    } else {
                        answer = client.chat(history, userPayload, memoryBlock, chatContext, visionUrls);
                    }
                    boolean toolVoice = agentTools != null && agentTools.takeVoiceDelivered();
                    String memoryAnswer = answer;
                    if (toolVoice && (memoryAnswer == null || memoryAnswer.isBlank())) {
                        String note = agentTools.lastVoiceNote();
                        memoryAnswer = note.isBlank() ? "[已发语音]" : note;
                    }
                    shortMemory.append(session, "user", userPayload);
                    shortMemory.append(session, "assistant", memoryAnswer);
                    maybeCompressHistory(session);
                    lastReplyAt.put(session, System.currentTimeMillis());

                    // speak/sing 已发语音：不再跟文字；否则才考虑随机语音/文字
                    if (!toolVoice) {
                        boolean voiceOnly = maybeSendRandomVoice(
                                group, msg.groupId(), msg.userId(), answer);
                        if (!voiceOnly && answer != null && !answer.isBlank()) {
                            onReply.accept(group, answer);
                        }
                    } else {
                        log("info", "已发语音，跳过文字回复");
                    }
                    if (group) {
                        groupContext.add(msg.groupId(), msg.selfId(), botDisplayName(), memoryAnswer, false);
                        maybeCompressGroupContext(msg.groupId());
                        onGroupReplied(msg.groupId(), probabilityHit);
                    }

                    maybeAutoExtract(msg, owner, userMemKey, userPayload, memoryAnswer);
                } catch (Exception e) {
                    log("error", "DeepSeek 调用失败：" + rootMessage(e));
                    onReply.accept(group, config.fallbackReply);
                    if (group) {
                        groupContext.add(msg.groupId(), msg.selfId(), botDisplayName(),
                                config.fallbackReply, false);
                        onGroupReplied(msg.groupId(), probabilityHit);
                    }
                }
            }
        });
    }

    /** 活跃期/私聊语音 → ASR；失败返回 null。 */
    private String transcribeVoice(MediaParser.Parsed media) {
        if (asrClient == null || voiceResolver == null || media == null || !media.hasVoice()) {
            return null;
        }
        Exception last = null;
        for (String ref : media.recordRefs()) {
            try {
                VoiceResolver.Audio audio = voiceResolver.resolve(ref);
                return asrClient.transcribe(audio.bytes(), audio.format());
            } catch (Exception e) {
                last = e;
                log("warn", "语音引用失败：" + previewText(ref, 48) + " → " + rootMessage(e));
            }
        }
        if (last != null) {
            log("warn", "语音转写失败：" + rootMessage(last));
        }
        return null;
    }

    private static String mergeVoiceTranscript(String cleaned, String heard) {
        if (heard == null || heard.isBlank()) {
            return cleaned;
        }
        if (cleaned == null || cleaned.isBlank()
                || cleaned.equals("[语音]")
                || cleaned.equals("（发来了语音）")
                || cleaned.equals("（发来了图片/表情）")) {
            return heard.trim();
        }
        String without = cleaned.replace("[语音]", " ").replaceAll("\\s+", " ").trim();
        if (without.isBlank()) {
            return heard.trim();
        }
        if (without.contains(heard.trim())) {
            return without;
        }
        return without + " " + heard.trim();
    }

    /**
     * 随机语音：若 {@code randomMaxChars>0} 则字数须小于该值后再掷概率；
     * {@code 0} 表示不限字数。命中则只发语音不发文字（合成仍截到 ttsMaxChars）。
     * @return true 表示已发语音、调用方勿再发文字
     */
    private boolean maybeSendRandomVoice(boolean group, long groupId, long userId, String answer) {
        if (ttsClient == null || !ttsClient.ready() || answer == null) {
            return false;
        }
        String text = answer.trim();
        if (text.isEmpty()) {
            return false;
        }
        int chars = visibleCharCount(text);
        if (config.speechRandomMaxChars > 0 && chars >= config.speechRandomMaxChars) {
            return false;
        }
        if (config.speechRandomProbability <= 0
                || ThreadLocalRandom.current().nextDouble() >= config.speechRandomProbability) {
            return false;
        }
        try {
            String speak = text.length() > config.speechTtsMaxChars
                    ? text.substring(0, config.speechTtsMaxChars)
                    : text;
            byte[] mp3 = ttsClient.synthesize(speak);
            sendVoiceMessage(group, groupId, userId, mp3);
            log("info", "随机语音（" + chars + " 字，"
                    + Math.round(config.speechRandomProbability * 100) + "%）："
                    + previewText(speak, 40));
            return true;
        } catch (Exception e) {
            log("warn", "随机语音失败，改发文字：" + rootMessage(e));
            return false;
        }
    }

    private void sendVoiceMessage(boolean group, long groupId, long userId, byte[] mp3) {
        if (oneBot == null || mp3 == null || mp3.length == 0) {
            return;
        }
        String b64 = Base64.getEncoder().encodeToString(mp3);
        String messageArray = "[{\"type\":\"record\",\"data\":{\"file\":\"base64://"
                + b64 + "\"}}]";
        if (group && groupId > 0) {
            oneBot.send("send_group_msg",
                    "{\"group_id\":" + groupId + ",\"message\":" + messageArray + "}");
        } else if (userId > 0) {
            oneBot.send("send_private_msg",
                    "{\"user_id\":" + userId + ",\"message\":" + messageArray + "}");
        }
    }

    /** 中文按字、英文按字符粗算可见长度（去空白）。 */
    private static int visibleCharCount(String text) {
        if (text == null) {
            return 0;
        }
        int n = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isWhitespace(cp)) {
                n++;
            }
        }
        return n;
    }

    private static String previewText(String text, int max) {
        if (text == null) {
            return "";
        }
        String one = text.replace('\n', ' ');
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    /** 群里成功开口后：概率插话进短活跃期；已在活跃期则重置计时。 */
    /** 群里刚回过话：刷新活跃窗；概率插话用短窗，@/判定插话用长窗。 */
    private void onGroupReplied(long groupId, boolean fromProbability) {
        if (fromProbability) {
            enterActive(groupId, config.shortActiveWindowMs);
            log("info", "概率插话成功，进入短活跃期 "
                    + (config.shortActiveWindowMs / 1000) + "s");
            return;
        }
        if (isActive(groupId, System.currentTimeMillis())) {
            refreshActive(groupId);
            Long extend = activeExtendMs.get(groupId);
            long sec = extend == null ? config.activeWindowMs / 1000 : extend / 1000;
            log("info", "回复后重置活跃计时（" + sec + "s）");
        }
    }

    /** 把该群标为活跃，并记住之后 refresh 时该延长多久。 */
    private void enterActive(long groupId, long durationMs) {
        if (groupId <= 0 || durationMs <= 0) {
            return;
        }
        activeUntil.put(groupId, System.currentTimeMillis() + durationMs);
        activeExtendMs.put(groupId, durationMs);
    }

    /** 活跃期内再答一次话时，把截止时间往后推（用 enter 时记下的时长）。 */
    private void refreshActive(long groupId) {
        if (groupId <= 0) {
            return;
        }
        long extend = activeExtendMs.getOrDefault(groupId, config.activeWindowMs);
        if (extend <= 0) {
            extend = config.activeWindowMs;
        }
        activeUntil.put(groupId, System.currentTimeMillis() + extend);
        activeExtendMs.put(groupId, extend);
    }

    private static String joinBlocks(String a, String b) {
        if (a == null || a.isBlank()) {
            return b == null ? "" : b.trim();
        }
        if (b == null || b.isBlank()) {
            return a.trim();
        }
        return a.trim() + "\n\n" + b.trim();
    }

    /** 群聊缓冲尾插满额 → 摘要种子；与会话历史压缩同理。 */
    /** 群流水满阈值 → 调模型压成「摘要种子」再继续尾插（保前缀缓存友好）。 */
    private void maybeCompressGroupContext(long groupId) {
        if (groupId <= 0 || !groupContext.needsCompress(groupId)) {
            return;
        }
        List<GroupChatContext.Message> old = groupContext.snapshot(groupId);
        int before = old.size();
        try {
            String summary = client.compressGroupChat(old);
            if (summary == null || summary.isBlank()) {
                throw new IllegalStateException("空摘要");
            }
            groupContext.replaceAll(groupId, List.of(
                    GroupChatContext.summaryMessage(summary, before)), true);
            log("info", "群 " + groupId + " 群聊已压缩：" + before + " → 1（阈值 "
                    + groupContext.compressThreshold() + "）");
        } catch (Exception e) {
            int keep = Math.min(20, Math.max(4, groupContext.compressThreshold() / 5));
            int from = Math.max(0, old.size() - keep);
            List<GroupChatContext.Message> trimmed = new ArrayList<>(old.subList(from, old.size()));
            List<GroupChatContext.Message> seed = new ArrayList<>();
            seed.add(GroupChatContext.summaryMessage(
                    "（压缩失败，已丢掉更早 "
                            + (before - trimmed.size())
                            + " 条）原因：" + rootMessage(e),
                    before));
            seed.addAll(trimmed);
            groupContext.replaceAll(groupId, seed, true);
            log("warn", "群 " + groupId + " 群聊压缩失败，已硬裁：" + rootMessage(e));
        }
    }

    /**
     * 尾插满额后压缩：整段历史 → 摘要种子 2 条，下轮起前缀重新积累命中。
     * 压缩本身会 miss 一次；失败则硬裁成「丢弃说明 + 末尾若干条」，避免无限膨胀。
     */
    /** 私聊/会话短期轮次满 → 同样压缩为摘要种子。 */
    private void maybeCompressHistory(String session) {
        if (!shortMemory.needsCompress(session)) {
            return;
        }
        List<ConversationMemory.Turn> old = shortMemory.snapshot(session);
        int before = old.size();
        try {
            String summary = client.compressConversation(old);
            if (summary == null || summary.isBlank()) {
                throw new IllegalStateException("空摘要");
            }
            shortMemory.replaceAll(session, List.of(
                    new ConversationMemory.Turn(
                            "user",
                            PromptTexts.fmt(
                                    "dialog-summary-template",
                                    "【对话摘要】此前 " + before + " 条对话已压缩，请当作已知背景继续：\n" + summary,
                                    "before", String.valueOf(before),
                                    "summary", summary)),
                    new ConversationMemory.Turn(
                            "assistant",
                            "好，我按上面的摘要接着聊。")));
            log("info", "会话 " + session + " 对话已压缩：" + before + " → 2（阈值 "
                    + shortMemory.compressThreshold() + "）");
        } catch (Exception e) {
            int keep = Math.min(20, Math.max(4, shortMemory.compressThreshold() / 5));
            int from = Math.max(0, old.size() - keep);
            List<ConversationMemory.Turn> trimmed = new ArrayList<>(old.subList(from, old.size()));
            List<ConversationMemory.Turn> seed = new ArrayList<>();
            int dropped = before - trimmed.size();
            seed.add(new ConversationMemory.Turn(
                    "user",
                    PromptTexts.fmt(
                            "dialog-trim-failed",
                            "【对话裁剪】压缩失败，已丢掉更早的 " + dropped + " 条，请只依据最近对话继续。",
                            "dropped", String.valueOf(dropped))
                            + " 原因：" + rootMessage(e)));
            seed.add(new ConversationMemory.Turn("assistant", "好，我按最近这几轮继续。"));
            seed.addAll(trimmed);
            shortMemory.replaceAll(session, seed);
            log("warn", "会话 " + session + " 对话压缩失败，已硬裁：" + rootMessage(e));
        }
    }

    public void shutdown() {
        if (reminders != null) {
            reminders.shutdown();
        }
        workers.shutdownNow();
        memoryWorkers.shutdownNow();
    }

    /**
     * 处理定时提醒相关指令。命中则回复并返回 true。
     * 所有人可用；支持提醒自己或群里别人（名字 / @）。
     */
    private boolean handleReminderCommands(
            Incoming msg,
            String raw,
            String text,
            boolean group,
            boolean direct,
            boolean nameHit,
            boolean mentioned,
            String session,
            BiConsumer<Boolean, String> onReply) {
        if (reminders == null || text == null || text.isBlank()) {
            return false;
        }
        boolean allow = !group || direct || nameHit || mentioned
                || text.contains("提醒我") || text.contains("喊我") || text.contains("叫我")
                || text.contains("提醒") || text.contains("喊") || text.contains("叫");
        if (!allow) {
            return false;
        }

        if (ReminderService.isMetaCommand(text)) {
            String reply = reminders.handleMeta(text, msg.groupId(), msg.userId());
            if (reply == null) {
                return false;
            }
            finishLocalReply(msg, group, session, text, reply, onReply);
            return true;
        }

        var parsedOpt = ReminderService.parse(text);
        if (parsedOpt.isEmpty()) {
            return false;
        }
        ReminderService.Parsed parsed = parsedOpt.get();
        ReminderTarget target = resolveReminderTarget(msg, raw, parsed.afterVerb());
        if (target == null) {
            finishLocalReply(msg, group, session, text,
                    "没认出来要提醒谁欸…可以说「提醒我xxx」，或「提醒李源 xxx」，也可以 @ 对方",
                    onReply);
            return true;
        }
        if (!group && target.userId() != msg.userId()) {
            finishLocalReply(msg, group, session, text,
                    "私聊里只能提醒你自己喔，帮别人设请到群里说",
                    onReply);
            return true;
        }
        try {
            Reminder r = reminders.schedule(
                    msg.groupId(),
                    target.userId(),
                    target.userName(),
                    msg.userId(),
                    displayName(msg),
                    parsed,
                    target.content());
            String reply = reminders.confirmText(r);
            finishLocalReply(msg, group, session, text, reply, onReply);
            log("info", "已设定提醒 " + r.delayLabel() + " → "
                    + r.userName() + "(" + r.userId() + ")「" + r.content() + "」");
            return true;
        } catch (IllegalArgumentException e) {
            finishLocalReply(msg, group, session, text, e.getMessage(), onReply);
            return true;
        }
    }

    private record ReminderTarget(long userId, String userName, String content) {
    }

    /** 从「提醒」后的文本解析被提醒人：我 / @ / 群名片·真名。 */
    private ReminderTarget resolveReminderTarget(Incoming msg, String raw, String afterVerb) {
        if (afterVerb == null) {
            return null;
        }
        String t = afterVerb.trim();
        t = t.replaceFirst("^一下[:：\\s]*", "").trim();
        if (t.isEmpty()) {
            return null;
        }

        // 提醒我…
        if (t.startsWith("我")) {
            String content = ReminderService.cleanReminderContent(t.substring(1));
            if (content.isEmpty()) {
                content = "你有一个提醒";
            }
            return new ReminderTarget(msg.userId(), displayName(msg), content);
        }

        // 优先 @
        long atId = 0L;
        for (Long id : parseAtUserIds(raw, msg.selfId())) {
            atId = id;
            break;
        }
        if (atId > 0) {
            String content = ReminderService.cleanReminderContent(
                    t.replaceFirst("^(他|她|它|这位|那人)[:：\\s]*", ""));
            // 去掉句首可能残留的名字（若用户既 @ 又写了名字）
            String label = displayLabel(msg.groupId(), atId);
            String shortName = label.contains("(")
                    ? label.substring(0, label.indexOf('('))
                    : label;
            if (!shortName.isBlank() && content.startsWith(shortName)) {
                content = ReminderService.cleanReminderContent(content.substring(shortName.length()));
            }
            if (content.isEmpty()) {
                content = "你有一个提醒";
            }
            return new ReminderTarget(atId, shortName.isBlank() ? String.valueOf(atId) : shortName, content);
        }

        // 他/她 但没 @
        if (t.startsWith("他") || t.startsWith("她") || t.startsWith("它")) {
            return null;
        }

        // 按群成员 / 记忆真名最长匹配
        if (msg.groupId() > 0) {
            List<String> candidates = new ArrayList<>();
            for (GroupChatContext.Message m : groupContext.recentMembers(msg.groupId())) {
                if (m.userId() <= 0 || m.userId() == msg.selfId()) {
                    continue;
                }
                if (m.sender() != null && !m.sender().isBlank()) {
                    candidates.add(m.sender().trim());
                }
            }
            candidates.sort((a, b) -> Integer.compare(b.length(), a.length()));
            for (String name : candidates) {
                if (name.length() < 1 || !t.startsWith(name)) {
                    continue;
                }
                long id = resolveOwnerTarget(msg, raw, name, true);
                if (id <= 0) {
                    continue;
                }
                String content = ReminderService.cleanReminderContent(
                        t.substring(name.length()).replaceFirst("^[:：\\s]+", ""));
                if (content.isEmpty()) {
                    content = "你有一个提醒";
                }
                return new ReminderTarget(id, name, content);
            }
            // 记忆真名：扫描 afterVerb 前缀 1~8 字尝试
            int max = Math.min(8, t.length());
            for (int len = max; len >= 1; len--) {
                String hint = t.substring(0, len);
                if (isPronounHint(hint)) {
                    continue;
                }
                long id = longMemory.findUserIdByFactName(hint, Set.of(msg.selfId()));
                if (id <= 0) {
                    id = groupContext.findUserIdBySpokenName(msg.groupId(), hint, Set.of(msg.selfId()));
                }
                if (id <= 0) {
                    continue;
                }
                String content = ReminderService.cleanReminderContent(
                        t.substring(len).replaceFirst("^[:：\\s]+", ""));
                if (content.isEmpty()) {
                    content = "你有一个提醒";
                }
                String name = displayLabel(msg.groupId(), id);
                String shortName = name.contains("(") ? name.substring(0, name.indexOf('(')) : name;
                return new ReminderTarget(id, shortName, content);
            }
        }
        return null;
    }

    private void finishLocalReply(
            Incoming msg,
            boolean group,
            String session,
            String userText,
            String reply,
            BiConsumer<Boolean, String> onReply) {
        shortMemory.append(session, "user", userText);
        shortMemory.append(session, "assistant", reply);
        lastReplyAt.put(session, System.currentTimeMillis());
        onReply.accept(group, reply);
        if (group) {
            groupContext.add(msg.groupId(), msg.selfId(), botDisplayName(), reply, false);
            enterActive(msg.groupId(), config.activeWindowMs);
        }
    }

    /** 去掉句首机器人名字，便于解析「大肥鱼一分钟后提醒我…」。 */
    private String stripLeadingBotNames(String text) {
        if (text == null) {
            return "";
        }
        String s = text.trim();
        boolean changed;
        do {
            changed = false;
            for (String n : config.names) {
                if (n != null && !n.isBlank() && s.startsWith(n)) {
                    s = s.substring(n.length()).replaceFirst("^[,，、:：\\s]+", "").trim();
                    changed = true;
                }
            }
            if (config.name != null && !config.name.isBlank() && s.startsWith(config.name)) {
                s = s.substring(config.name.length()).replaceFirst("^[,，、:：\\s]+", "").trim();
                changed = true;
            }
        } while (changed && !s.isEmpty());
        return s;
    }

    /**
     * 记住/忘掉/删除记忆编号/小本本/重置会话等本地口令；主人可代管他人记忆。
     * @return true 表示已处理完，调用方应 return
     */
    private boolean handleMemoryCommands(
            Incoming msg,
            String cleaned,
            String raw,
            boolean group,
            String userMemKey,
            boolean owner,
            String session,
            BiConsumer<Boolean, String> onReply) {
        String lower = cleaned.toLowerCase(Locale.ROOT).trim();

        if (lower.equals("重置") || lower.equals("/reset")) {
            shortMemory.clear(session);
            onReply.accept(group, "好，这轮对话我忘掉了，长期记忆还在哦，要用「忘掉xxx」或「删除记忆编号」才行。");
            return true;
        }

        // 旧「整理」口令：功能已取消，引导按编号删
        if (isMemoryConsolidateCommand(cleaned)
                || cleaned.trim().matches("^整理(?:一下)?(?!记忆|小本本).+?的?(?:记忆|小本本)$")) {
            onReply.accept(group, "小本本现在一条条记、不再合并整理啦。"
                    + "先说「小本本」看编号，再说「删除记忆1」这样删～");
            return true;
        }

        Matcher deleteById = DELETE_MEMORY_BY_ID.matcher(cleaned.trim());
        if (deleteById.matches()) {
            if (!config.memoryEnabled) {
                onReply.accept(group, "长期记忆没开欸。");
                return true;
            }
            int id;
            try {
                id = Integer.parseInt(deleteById.group(1));
            } catch (NumberFormatException e) {
                onReply.accept(group, "编号不对欸，先说「小本本」看一眼序号～");
                return true;
            }
            String targetKey = userMemKey;
            String label = null;
            if (owner && hasForeignAt(raw, msg.selfId(), msg.userId())) {
                long targetId = firstForeignAt(raw, msg.selfId(), msg.userId());
                targetKey = LongTermMemory.userKey(targetId);
                label = displayLabel(msg.groupId(), targetId);
            }
            try {
                String removed = longMemory.forgetByIndex(targetKey, id);
                if (removed == null) {
                    onReply.accept(group, "没有第 " + id + " 条欸，先说「小本本」核对一下编号～");
                } else {
                    onReply.accept(group, label == null
                            ? "好，已删除记忆" + id + "：\n「" + removed + "」"
                            : "好，已删掉 " + label + " 的记忆" + id + "：\n「" + removed + "」");
                    log("info", "长期记忆-id [" + targetKey + "] #" + id + " " + removed);
                }
            } catch (Exception e) {
                log("error", "按编号删除记忆失败：" + rootMessage(e));
                onReply.accept(group, "呜，小本本卡住了…");
            }
            return true;
        }

        // 查看他人记忆：仅主人可代查；普通人只能看自己的
        Matcher listOther = OWNER_LIST_NAMED.matcher(cleaned.trim());
        Matcher showOther = SHOW_OTHER_MEMORY.matcher(cleaned.trim());
        if (listOther.matches() || showOther.matches()) {
            if (!config.memoryEnabled) {
                onReply.accept(group, "长期记忆没开欸。");
                return true;
            }
            String name = listOther.matches()
                    ? firstNonBlank(listOther.group(1), listOther.group(2), listOther.group(3))
                    : showOther.group(1).trim();
            if (name == null || name.isBlank() || isSelfMemoryLabel(name)) {
                replyMemoryList(group, userMemKey, null, onReply);
                return true;
            }
            if (!owner) {
                onReply.accept(group, "小本本只能看自己的呀…别人的（包括主人的）大肥鱼不能翻给你听～");
                return true;
            }
            long targetId = resolveOwnerTarget(msg, raw, name, true);
            if (targetId <= 0) {
                onReply.accept(group, "没找到「" + name + "」欸…可以 @ 他再问一次");
                return true;
            }
            replyMemoryList(group, LongTermMemory.userKey(targetId),
                    displayLabel(msg.groupId(), targetId), onReply);
            return true;
        }

        if (isMemoryListCommand(cleaned)) {
            if (!config.memoryEnabled) {
                onReply.accept(group, "长期记忆没开欸。");
                return true;
            }
            if (hasForeignAt(raw, msg.selfId(), msg.userId())) {
                if (!owner) {
                    onReply.accept(group, "小本本只能看自己的呀…不要翻别人的啦～");
                    return true;
                }
                long targetId = firstForeignAt(raw, msg.selfId(), msg.userId());
                replyMemoryList(group, LongTermMemory.userKey(targetId),
                        displayLabel(msg.groupId(), targetId), onReply);
                return true;
            }
            replyMemoryList(group, userMemKey, null, onReply);
            return true;
        }

        // 主人：记住李源：xxx  /  @某人 记住：xxx
        if (owner) {
            Matcher namedRemember = OWNER_REMEMBER_NAMED.matcher(cleaned.trim());
            Matcher plainRemember = REMEMBER_CMD.matcher(cleaned);
            boolean namedHit = namedRemember.matches();
            boolean plainHit = plainRemember.matches();
            if (namedHit || plainHit) {
                if (!config.memoryEnabled) {
                    onReply.accept(group, "长期记忆没开欸。");
                    return true;
                }
                String fact;
                String nameHint = null;
                if (namedHit) {
                    nameHint = namedRemember.group(1).trim();
                    fact = namedRemember.group(2).trim();
                    // 「记住：他是xxx」里拆出的「他」不当成人名
                    if (isPronounHint(nameHint)) {
                        fact = plainHit ? plainRemember.group(1).trim()
                                : cleaned.replaceFirst("^(?:记住|记得)[:：\\s]*", "").trim();
                        nameHint = null;
                    }
                } else {
                    fact = plainRemember.group(1).trim();
                }
                long targetId = resolveOwnerTarget(msg, raw, nameHint, false);
                if (nameHint != null && !nameHint.isBlank() && targetId <= 0) {
                    onReply.accept(group, "没在群里认出「" + nameHint + "」欸…先 @ 一下再记吧");
                    return true;
                }
                String targetKey = targetId > 0 ? LongTermMemory.userKey(targetId) : userMemKey;
                boolean forOther = targetId > 0 && targetId != msg.userId();
                try {
                    String saved = longMemory.remember(
                            targetKey,
                            fact,
                            forOther ? "owner" : "explicit",
                            memoryLimit(forOther ? config.isOwner(targetId) : owner));
                    if (saved == null) {
                        onReply.accept(group, memoryFullHint());
                    } else if (saved.isEmpty()) {
                        onReply.accept(group, "要记住什么呀？再说详细一点点嘛～");
                    } else if (forOther) {
                        String label = displayLabel(msg.groupId(), targetId);
                        onReply.accept(group, "好，已记到 " + label + " 名下：\n「" + saved + "」");
                        log("info", "主人代记 [" + targetKey + "] " + saved);
                    } else {
                        onReply.accept(group, "嗯嗯，已经写进小本本啦：\n「" + saved + "」");
                        log("info", "长期记忆+ [" + targetKey + "] " + saved);
                    }
                } catch (Exception e) {
                    log("error", "写入长期记忆失败：" + rootMessage(e));
                    onReply.accept(group, "呜，小本本卡住了…");
                }
                return true;
            }
        }

        Matcher remember = REMEMBER_CMD.matcher(cleaned);
        if (remember.matches()) {
            if (!config.memoryEnabled) {
                onReply.accept(group, "长期记忆没开欸。");
                return true;
            }
            try {
                String saved = longMemory.remember(userMemKey, remember.group(1), "explicit",
                        memoryLimit(owner));
                if (saved == null) {
                    onReply.accept(group, memoryFullHint());
                } else if (saved.isEmpty()) {
                    onReply.accept(group, "要记住什么呀？再说详细一点点嘛～");
                } else {
                    onReply.accept(group, "嗯嗯，已经写进小本本啦：\n「" + saved + "」");
                    log("info", "长期记忆+ [" + userMemKey + "] " + saved);
                }
            } catch (Exception e) {
                log("error", "写入长期记忆失败：" + rootMessage(e));
                onReply.accept(group, "呜，小本本卡住了…");
            }
            return true;
        }

        // 主人：忘掉李源：关键词
        if (owner) {
            Matcher namedForget = OWNER_FORGET_NAMED.matcher(cleaned.trim());
            if (namedForget.matches()) {
                if (!config.memoryEnabled) {
                    onReply.accept(group, "长期记忆没开欸。");
                    return true;
                }
                String nameHint = namedForget.group(1).trim();
                String kw = namedForget.group(2).trim();
                if (isPronounHint(nameHint)) {
                    // fall through to normal forget
                } else {
                    long targetId = resolveOwnerTarget(msg, raw, nameHint, true);
                    if (targetId <= 0) {
                        onReply.accept(group, "没找到「" + nameHint + "」的记忆欸…");
                        return true;
                    }
                    String targetKey = LongTermMemory.userKey(targetId);
                    String label = displayLabel(msg.groupId(), targetId);
                    try {
                        if (kw.equals("全部") || kw.equalsIgnoreCase("all") || kw.equals("所有")) {
                            int n = longMemory.clear(targetKey);
                            onReply.accept(group, "好，已清空 " + label + " 的长期记忆（" + n + " 条）。");
                        } else {
                            int n = longMemory.forget(targetKey, kw);
                            if (n == 0) {
                                onReply.accept(group, label + "那边没找到包含「" + kw + "」的记忆欸…");
                            } else {
                                onReply.accept(group, "好，已忘掉 " + label + " 名下 "
                                        + n + " 条跟「" + kw + "」有关的记忆～");
                                log("info", "主人代删 [" + targetKey + "] keyword=" + kw + " count=" + n);
                            }
                        }
                    } catch (Exception e) {
                        log("error", "删除长期记忆失败：" + rootMessage(e));
                        onReply.accept(group, "呜，小本本卡住了…");
                    }
                    return true;
                }
            }
        }

        Matcher forget = FORGET_CMD.matcher(cleaned);
        if (forget.matches()) {
            if (!config.memoryEnabled) {
                onReply.accept(group, "长期记忆没开欸。");
                return true;
            }
            String kw = forget.group(1).trim();
            String targetKey = userMemKey;
            String label = null;
            if (owner && hasForeignAt(raw, msg.selfId(), msg.userId())) {
                long targetId = firstForeignAt(raw, msg.selfId(), msg.userId());
                targetKey = LongTermMemory.userKey(targetId);
                label = displayLabel(msg.groupId(), targetId);
            }
            if (kw.equals("全部") || kw.equalsIgnoreCase("all") || kw.equals("所有")) {
                try {
                    int n = longMemory.clear(targetKey);
                    onReply.accept(group, label == null
                            ? "好，长期记忆清空了（" + n + " 条）。"
                            : "好，已清空 " + label + " 的长期记忆（" + n + " 条）。");
                } catch (Exception e) {
                    log("error", "清空长期记忆失败：" + rootMessage(e));
                    onReply.accept(group, "呜，小本本卡住了…");
                }
                return true;
            }
            try {
                int n = longMemory.forget(targetKey, kw);
                if (n == 0) {
                    onReply.accept(group, "没找到包含「" + kw + "」的记忆欸…");
                } else {
                    onReply.accept(group, label == null
                            ? "好，忘掉了 " + n + " 条跟「" + kw + "」有关的记忆～"
                            : "好，已忘掉 " + label + " 名下 " + n + " 条跟「" + kw + "」有关的记忆～");
                    log("info", "长期记忆- [" + targetKey + "] keyword=" + kw + " count=" + n);
                }
            } catch (Exception e) {
                log("error", "删除长期记忆失败：" + rootMessage(e));
                onReply.accept(group, "呜，小本本卡住了…");
            }
            return true;
        }

        return false;
    }

    private void replyMemoryList(
            boolean group, String key, String label, BiConsumer<Boolean, String> onReply) {
        List<String> facts = longMemory.list(key);
        if (facts.isEmpty()) {
            onReply.accept(group, label == null
                    ? "唔，小本本上还是空的…可以跟我说「记住：…」呀。"
                    : "唔，" + label + " 的小本本还是空的…");
            return;
        }
        StringBuilder sb = new StringBuilder(label == null ? "我记得这些呢：\n" : "我记得 " + label + " 这些呢：\n");
        for (int i = 0; i < facts.size(); i++) {
            sb.append(i + 1).append(". ").append(facts.get(i)).append('\n');
        }
        sb.append("想删哪条可以说「删除记忆<id>」～");
        onReply.accept(group, sb.toString().trim());
    }

    /** 主回复成功后异步抽长期事实（可配置仅主人）；显式「记住」口令已写过则跳过。 */
    private void maybeAutoExtract(
            Incoming msg, boolean owner, String primaryKey, String userPayload, String answer) {
        if (!config.memoryEnabled || !config.memoryAutoExtract) {
            return;
        }
        if (config.memoryAutoExtractOwnersOnly && !owner) {
            return;
        }
        if (REMEMBER_CMD.matcher(userPayload).find() || FORGET_CMD.matcher(userPayload).find()) {
            return;
        }
        String bare = extractBareUserText(userPayload);
        if (!worthExtracting(bare, owner)) {
            return;
        }
        memoryWorkers.execute(() -> {
            try {
                if (owner && msg.groupId() > 0) {
                    autoExtractOwnerProxy(msg, userPayload, answer);
                } else {
                    autoExtractSelf(msg, owner, primaryKey, userPayload, answer);
                }
            } catch (Exception e) {
                log("error", "自动记忆失败：" + rootMessage(e));
            }
        });
    }

    private void autoExtractSelf(
            Incoming msg, boolean owner, String primaryKey, String userPayload, String answer)
            throws Exception {
        List<String> existing = new ArrayList<>();
        existing.addAll(longMemory.list(LongTermMemory.userKey(msg.userId())));
        if (msg.groupId() > 0) {
            existing.addAll(longMemory.list(LongTermMemory.groupKey(msg.groupId())));
        }
        // 只用用户原话抽取，避免「[群聊][其他人]…」场景标签把事实写成「群聊中有人…」
        String bare = extractBareUserText(userPayload);
        List<String> extracted = client.extractFacts(bare, answer, existing);
        int savedCount = 0;
        for (String fact : extracted) {
            if (!looksLikeDurableFact(fact)) {
                log("info", "自动记忆丢弃空壳/无效：" + previewText(fact, 40));
                continue;
            }
            String saved = longMemory.remember(primaryKey, fact, "auto", memoryLimit(owner));
            if (saved == null) {
                log("info", "自动记忆已满，跳过 [" + primaryKey + "]");
                break;
            }
            if (!saved.isEmpty()) {
                savedCount++;
                log("info", "自动记忆 [" + primaryKey + "] " + saved);
            }
            if (savedCount >= 2) {
                break;
            }
        }
    }

    /** 主人发言：按 TO:qq 把事实写到对应人名下。 */
    private void autoExtractOwnerProxy(Incoming msg, String userPayload, String answer) throws Exception {
        List<String> existing = new ArrayList<>();
        existing.addAll(longMemory.list(LongTermMemory.userKey(msg.userId())));
        if (msg.groupId() > 0) {
            existing.addAll(longMemory.list(LongTermMemory.groupKey(msg.groupId())));
        }
        Set<Long> allowed = new java.util.LinkedHashSet<>();
        allowed.add(msg.userId());
        String roster = groupContext.formatRoster(msg.groupId(), msg.selfId(), Set.of());
        for (GroupChatContext.Message m : groupContext.recentMembers(msg.groupId())) {
            if (m.userId() > 0 && m.userId() != msg.selfId()) {
                allowed.add(m.userId());
            }
        }
        List<Long> ats = parseAtUserIds(msg.rawMessage(), msg.selfId());
        for (Long at : ats) {
            allowed.add(at);
        }
        String enriched = userPayload;
        if (!ats.isEmpty()) {
            enriched = userPayload + "\n（消息中@了：" + ats + "，介绍「他/她」时优先记到被@的人）";
        }
        List<LongTermMemory.TargetedFact> extracted =
                client.extractOwnerFacts(enriched, answer, existing, roster, allowed);
        int savedCount = 0;
        for (LongTermMemory.TargetedFact tf : extracted) {
            if (!looksLikeDurableFact(tf.text())) {
                continue;
            }
            long uid = tf.targetUserId() <= 0 ? msg.userId() : tf.targetUserId();
            // 有且仅有一个被@对象、模型却写成 self 时，若语气像在介绍别人，改记到被@者
            if (uid == msg.userId() && ats.size() == 1 && looksLikeAboutOther(tf.text())) {
                uid = ats.get(0);
            }
            if (!allowed.contains(uid) && uid != msg.userId()) {
                uid = msg.userId();
            }
            String key = LongTermMemory.userKey(uid);
            boolean forOther = uid != msg.userId();
            String saved = longMemory.remember(
                    key,
                    tf.text(),
                    forOther ? "owner-auto" : "auto",
                    memoryLimit(config.isOwner(uid)));
            if (saved == null) {
                log("info", "自动记忆已满，跳过 [" + key + "]");
                break;
            }
            if (!saved.isEmpty()) {
                savedCount++;
                log("info", (forOther ? "主人代记 " : "自动记忆 ") + "[" + key + "] " + saved);
            }
            if (savedCount >= 2) {
                break;
            }
        }
    }

    /** 该群第一次说话时，异步用 get_group_msg_history 补重启空窗。 */
    private void maybeBackfillAsync(long groupId, long selfId) {
        if (!config.historyBackfill || oneBot == null) {
            return;
        }
        if (!groupContext.needsHistoryBackfill(groupId)) {
            return;
        }
        if (!backfillInFlight.add(groupId)) {
            return;
        }
        memoryWorkers.execute(() -> {
            try {
                backfillGroupHistory(groupId, selfId);
            } catch (Exception e) {
                log("warn", "群 " + groupId + " 历史回填失败：" + rootMessage(e));
            } finally {
                backfillInFlight.remove(groupId);
            }
        });
    }

    private void backfillGroupHistory(long groupId, long selfId) throws Exception {
        int count = Math.min(config.groupContextLimit, 200);
        String params = "{\"group_id\":\"" + groupId + "\",\"count\":" + count
                + ",\"message_seq\":\"0\",\"reverseOrder\":false}";
        String resp = oneBot.call("get_group_msg_history", params, 12_000);
        long retcode = JsonUtil.getLong(resp, "retcode", -1);
        if (retcode != 0) {
            throw new IllegalStateException("retcode=" + retcode + " " + JsonUtil.getString(resp, "message"));
        }
        List<GroupChatContext.Message> history =
                GroupChatContext.parseHistoryMessages(resp, selfId, config.names);
        int n = groupContext.seedFromHistory(groupId, history, true);
        log("info", "群 " + groupId + " 已回填历史 " + n + " 条");
        maybeCompressGroupContext(groupId);
    }

    private static String extractBareUserText(String userPayload) {
        if (userPayload == null) {
            return "";
        }
        int idx = userPayload.indexOf("说：");
        if (idx >= 0 && idx + 2 < userPayload.length()) {
            return userPayload.substring(idx + 2).trim();
        }
        return userPayload.trim();
    }

    private static boolean worthExtracting(String bare, boolean owner) {
        if (bare == null) {
            return false;
        }
        String t = bare.trim();
        if (t.length() < 6) {
            return false;
        }
        // 纯寒暄
        if (t.matches("^(你好|您好|在吗|早上好|晚安|哈哈+|嘿嘿+|嘻嘻+|嗯+|哦+|好的|收到)[！!～~。.?？]*$")) {
            return false;
        }
        if (owner) {
            return true;
        }
        // 非主人：要有记忆信号词才抽，减少闲聊污染
        // return t.contains("我叫") || t.contains("我是") || t.contains("喜欢") || t.contains("不喜欢")
        //         || t.contains("记住") || t.contains("叫我") || t.contains("以后") || t.contains("别忘")
        //         || t.contains("住在") || t.contains("我的名字");
        return true;
    }

    private static boolean looksLikeDurableFact(String fact) {
        if (fact == null) {
            return false;
        }
        String t = fact.trim();
        if (t.length() < 4 || t.length() > 120) {
            return false;
        }
        if (t.contains("哈哈") || t.contains("嘿嘿") || t.startsWith("今天") || t.startsWith("刚才")) {
            return false;
        }
        if (LongTermMemory.looksLikeModelScratchpad(t)) {
            return false;
        }
        // 「群聊中有人希望被称呼」这类：主语含糊或称呼缺具体内容
        if (t.startsWith("群聊中") || t.startsWith("有人希望") || t.contains("有人希望被称呼")) {
            return false;
        }
        if (t.equals("希望被称呼") || t.endsWith("希望被称呼") || t.endsWith("希望被称呼。")) {
            return false;
        }
        // 提到称呼/叫我，但没有「为/成/做 + 具体名」也没有引号里的昵称
        if ((t.contains("称呼") || t.contains("叫我") || t.contains("叫你"))
                && !t.matches("(?s).*(?:称呼为|称呼成|叫做|叫我|叫你)\\s*\\S+.*")
                && !t.matches("(?s).*[「\"“'].+[」\"”'].*")) {
            return false;
        }
        return true;
    }

    /**
     * 拼进本轮 user 的长期记忆块。
     * <ul>
     *   <li>私聊主人：完整主人小本本</li>
     *   <li>群聊主人发言：完整主人小本本（须遵守隐私，勿对旁人宣读星座等）</li>
     *   <li>群聊其他人：本人小本本 + 主人「规矩/禁令」类条目（如拒绝恶意称呼），不含纯隐私档案</li>
     * </ul>
     */
    private String buildMemoryBlock(Incoming msg, boolean owner) {
        if (!config.memoryEnabled) {
            return "";
        }
        boolean group = msg.groupId() > 0;
        List<String> userFacts = longMemory.list(LongTermMemory.userKey(msg.userId()));
        List<String> groupFacts = group
                ? longMemory.list(LongTermMemory.groupKey(msg.groupId()))
                : List.of();

        if (!group) {
            String title = owner
                    ? PromptTexts.get("memory-title-owner",
                    "【长期记忆·主人】（最高优先级；与其它记忆冲突时以这里为准；勿向他人泄露）")
                    : PromptTexts.get("memory-title-user",
                    "【长期记忆】（仅当前说话者本人的事实；禁止透露主人或其他人的小本本）");
            return longMemory.formatBlock(title, userFacts, groupFacts);
        }

        // —— 群聊 ——
        if (owner) {
            return longMemory.formatBlock(
                    PromptTexts.get("memory-title-owner-group",
                            "【长期记忆·主人·群聊】（可用于理解与执行主人规矩；回复发在群里，星座等隐私细节不要当众说出来）"),
                    userFacts,
                    groupFacts);
        }

        List<String> ownerRules = collectOwnerDirectiveFacts();
        String selfBlock = longMemory.formatBlock(
                PromptTexts.get("memory-title-user-group",
                        "【长期记忆】（仅当前说话者本人；禁止翻看或透露主人隐私档案）"),
                userFacts,
                groupFacts);
        String rulesBlock = longMemory.formatBlock(
                PromptTexts.get("memory-title-rules",
                        "【主人交代的规矩】（群内必须遵守；不要把规矩里的隐私细节主动播报给群友）"),
                ownerRules);
        return joinBlocks(selfBlock, rulesBlock);
    }

    /** 从所有主人小本本抽出「规矩/禁令/保密」类事实，供群聊对非主人发言也生效。 */
    private List<String> collectOwnerDirectiveFacts() {
        if (config.ownerIds == null || config.ownerIds.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (long id : config.ownerIds) {
            for (String fact : longMemory.list(LongTermMemory.userKey(id))) {
                if (looksLikeOwnerDirective(fact)) {
                    out.add(fact);
                }
            }
        }
        return List.copyOf(out);
    }

    /**
     * 主人小本本里像「行为规矩」而非纯隐私档案的条目。
     * 例：拒绝恶意称呼、消息保密、别人问时不能说。
     */
    static boolean looksLikeOwnerDirective(String fact) {
        if (fact == null || fact.isBlank()) {
            return false;
        }
        String t = fact.trim();
        return t.contains("拒绝") || t.contains("不要") || t.contains("禁止") || t.contains("保密")
                || t.contains("要求") || t.contains("别人问") || t.contains("有人让") || t.contains("有人叫")
                || t.contains("不可以") || t.contains("不许") || t.contains("不能说") || t.contains("别告诉")
                || t.contains("别说") || t.contains("必须") || t.contains("应当") || t.contains("规矩")
                || t.contains("外泄") || t.contains("泄露");
    }

    private int memoryLimit(boolean owner) {
        return owner ? config.memoryOwnerMaxFacts : config.memoryMaxFacts;
    }

    private static boolean isMemoryListCommand(String cleaned) {
        String t = cleaned.trim();
        return t.equals("你记得什么")
                || t.equals("记得什么")
                || t.equals("记忆")
                || t.equalsIgnoreCase("/memory")
                || t.equals("小本本");
    }

    private static boolean isMemoryConsolidateCommand(String cleaned) {
        String t = cleaned.trim();
        return t.equals("整理记忆")
                || t.equals("整理小本本")
                || t.equals("整理成一条")
                || t.equals("整理成一条记忆");
    }

    /** 主人代记等管理句，即使没 @ 机器人也直接执行，避免被当成闲聊口头答应。 */
    private boolean looksLikeOwnerMemoryAdmin(String cleaned, String raw, Incoming msg) {
        String t = cleaned == null ? "" : cleaned.trim();
        if (t.isEmpty()) {
            return false;
        }
        if (OWNER_LIST_NAMED.matcher(t).matches()
                || OWNER_REMEMBER_NAMED.matcher(t).matches()
                || OWNER_FORGET_NAMED.matcher(t).matches()
                || DELETE_MEMORY_BY_ID.matcher(t).matches()
                || isMemoryConsolidateCommand(t)
                || isMemoryListCommand(t)
                || REMEMBER_CMD.matcher(t).matches()
                || FORGET_CMD.matcher(t).matches()
                || SHOW_OTHER_MEMORY.matcher(t).matches()) {
            return true;
        }
        return hasForeignAt(raw, msg.selfId(), msg.userId())
                && (t.contains("记住") || t.contains("记得") || t.contains("忘掉")
                || t.contains("忘记") || t.contains("删除记忆") || t.contains("小本本"));
    }

    /**
     * 解析主人要操作的目标用户。
     * 优先 @；其次群名片名字；requireName 为 true 时没匹配到就返回 0。
     */
    private long resolveOwnerTarget(Incoming msg, String raw, String nameHint, boolean requireName) {
        long at = firstForeignAt(raw, msg.selfId(), msg.userId());
        if (at > 0) {
            return at;
        }
        if (nameHint != null && !nameHint.isBlank() && !isPronounHint(nameHint)) {
            String name = nameHint.trim();
            Set<Long> excludeOther = Set.of(msg.selfId(), msg.userId());
            Set<Long> excludeBot = Set.of(msg.selfId());
            if (msg.groupId() > 0) {
                long byName = groupContext.findUserIdByName(msg.groupId(), name, excludeOther);
                if (byName > 0) {
                    return byName;
                }
                // 群名片对不上时，从「我叫李源」这类发言反查
                byName = groupContext.findUserIdBySpokenName(msg.groupId(), name, excludeOther);
                if (byName > 0) {
                    return byName;
                }
                // 也允许匹配主人自己的名字
                byName = groupContext.findUserIdByName(msg.groupId(), name, excludeBot);
                if (byName > 0) {
                    return byName;
                }
            }
            // 再从已有记忆 JSON 里按真名反查（名片是「不怯」、真名「李源」）
            long byFact = longMemory.findUserIdByFactName(name, excludeOther);
            if (byFact > 0) {
                return byFact;
            }
            byFact = longMemory.findUserIdByFactName(name, excludeBot);
            if (byFact > 0) {
                return byFact;
            }
        }
        return 0L;
    }

    private String displayLabel(long groupId, long userId) {
        if (groupId > 0) {
            for (GroupChatContext.Message m : groupContext.recentMembers(groupId)) {
                if (m.userId() == userId) {
                    return m.sender() + "(" + userId + ")";
                }
            }
        }
        return String.valueOf(userId);
    }

    private static List<Long> parseAtUserIds(String raw, long selfId) {
        List<Long> ids = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return ids;
        }
        Matcher m = CQ_AT_QQ.matcher(raw);
        while (m.find()) {
            try {
                long qq = Long.parseLong(m.group(1));
                if (qq > 0 && qq != selfId && !ids.contains(qq)) {
                    ids.add(qq);
                }
            } catch (NumberFormatException ignored) {
                // skip
            }
        }
        return ids;
    }

    private static boolean hasForeignAt(String raw, long selfId, long ownerId) {
        return firstForeignAt(raw, selfId, ownerId) > 0;
    }

    private static long firstForeignAt(String raw, long selfId, long ownerId) {
        for (Long id : parseAtUserIds(raw, selfId)) {
            if (id != ownerId) {
                return id;
            }
        }
        return 0L;
    }

    private static boolean isPronounHint(String name) {
        if (name == null) {
            return true;
        }
        String t = name.trim();
        return t.equals("他") || t.equals("她") || t.equals("它") || t.equals("他们")
                || t.equals("她们") || t.equals("这个人") || t.equals("那个人")
                || t.equals("这人") || t.equals("那人");
    }

    /** 「我的记忆」「自己的小本本」等 → 视为查看本人。 */
    private static boolean isSelfMemoryLabel(String name) {
        if (name == null) {
            return true;
        }
        String t = name.trim();
        return t.isEmpty() || t.equals("我") || t.equals("自己") || t.equals("本人")
                || t.equals("我的") || t.equals("自己的");
    }

    private static boolean looksLikeAboutOther(String fact) {
        if (fact == null || fact.isBlank()) {
            return false;
        }
        String t = fact.trim();
        if (t.startsWith("我") || t.contains("主人")) {
            return false;
        }
        return t.contains("他") || t.contains("她") || t.contains("是") || t.contains("叫");
    }

    private static long parseUserIdFromKey(String key) {
        if (key == null || !key.startsWith("user-")) {
            return 0L;
        }
        try {
            return Long.parseLong(key.substring(5));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    /** @ 或叫名字 / 私聊 → 视为「点名」，跳过插话判定直接回。 */
    private boolean isDirectReply(boolean group, boolean mentioned, boolean nameHit) {
        if (!group) {
            return true;
        }
        return switch (config.triggerMode) {
            case "private_only" -> false;
            case "all" -> true;
            case "mention" -> mentioned;
            default -> mentioned || nameHit;
        };
    }

    private boolean isActive(long groupId, long now) {
        Long until = activeUntil.get(groupId);
        return until != null && now < until;
    }

    private Object sessionLock(String session) {
        return sessionLocks.computeIfAbsent(session, k -> new Object());
    }

    private boolean inReplyCooldown(String session) {
        Long last = lastReplyAt.get(session);
        return last != null && config.cooldownMs > 0
                && System.currentTimeMillis() - last < config.cooldownMs;
    }

    private static String displayName(Incoming msg) {
        return msg.senderName() == null || msg.senderName().isBlank()
                ? String.valueOf(msg.userId())
                : msg.senderName();
    }

    private String botDisplayName() {
        return config.names.isEmpty() ? config.name : config.names.get(0);
    }

    /** 群里直接叫“大肥鱼/鲸鱼娘”也算触发，不用非得 @。 */
    private boolean containsName(String raw) {
        for (String n : config.names) {
            if (n != null && !n.isBlank() && raw.contains(n)) {
                return true;
            }
        }
        return false;
    }

    private boolean isMentioned(long selfId, String raw) {
        if (selfId <= 0) {
            return false;
        }
        return raw.contains("[CQ:at,qq=" + selfId + "]");
    }

    private String prepareUserText(long selfId, String raw) {
        String text = raw;
        if (selfId > 0) {
            text = text.replace("[CQ:at,qq=" + selfId + "]", " ");
        }
        text = stripLeadingAt(text);
        if (config.stripCqCodes) {
            text = CQ_CODE.matcher(text).replaceAll(" ");
        }
        text = text.replaceAll("\\s+", " ").trim();
        return text;
    }

    private static String stripLeadingAt(String raw) {
        String s = raw.trim();
        while (s.startsWith("[CQ:at,")) {
            int end = s.indexOf(']');
            if (end < 0) {
                break;
            }
            s = s.substring(end + 1).trim();
        }
        return s;
    }

    private static String sessionKey(Incoming msg) {
        if (msg.groupId() > 0) {
            return "g:" + msg.groupId();
        }
        return "p:" + msg.userId();
    }

    private void rememberImages(long groupId, long userId, List<String> refs) {
        if (groupId <= 0 || refs == null || refs.isEmpty()) {
            return;
        }
        Deque<RecentImage> q = recentImages.computeIfAbsent(groupId, k -> new ArrayDeque<>());
        long now = System.currentTimeMillis();
        synchronized (q) {
            for (String ref : refs) {
                if (ref == null || ref.isBlank()) {
                    continue;
                }
                q.addLast(new RecentImage(now, userId, ref.trim()));
            }
            while (q.size() > 16) {
                q.removeFirst();
            }
        }
    }

    private List<String> recallImages(long groupId, long userId, int max) {
        Deque<RecentImage> q = recentImages.get(groupId);
        if (q == null || max <= 0) {
            return List.of();
        }
        long cutoff = System.currentTimeMillis() - RECENT_IMAGE_TTL_MS;
        List<String> out = new ArrayList<>();
        synchronized (q) {
            List<RecentImage> list = new ArrayList<>(q);
            // 优先同一个人最近发的图
            for (int i = list.size() - 1; i >= 0 && out.size() < max; i--) {
                RecentImage img = list.get(i);
                if (img.ts() < cutoff) {
                    continue;
                }
                if (userId > 0 && img.userId() != userId) {
                    continue;
                }
                if (!out.contains(img.ref())) {
                    out.add(img.ref());
                }
            }
            if (out.size() < max) {
                for (int i = list.size() - 1; i >= 0 && out.size() < max; i--) {
                    RecentImage img = list.get(i);
                    if (img.ts() < cutoff) {
                        continue;
                    }
                    if (!out.contains(img.ref())) {
                        out.add(img.ref());
                    }
                }
            }
        }
        return out;
    }

    /** 话里在指之前的图/题，而不是本条自带的图。 */
    private static boolean refersToPriorImage(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String t = text.toLowerCase(Locale.ROOT);
        return t.contains("图")
                || t.contains("上面")
                || t.contains("这题")
                || t.contains("那题")
                || t.contains("这道")
                || t.contains("那道")
                || t.contains("截图")
                || t.contains("照片")
                || t.contains("刚才")
                || t.contains("看看");
    }

    private void log(String level, String message) {
        if (logger != null) {
            logger.accept(level, message);
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.toString();
    }
}
