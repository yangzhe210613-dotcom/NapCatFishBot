package fishbot.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import fishbot.util.JsonUtil;

/**
 * 运行时配置快照（不可变字段）。
 *
 * <p>由 {@link #load} 读 {@code config/agent.json}，人设正文可外挂 {@code persona.txt}。
 * 字段名与 JSON 路径基本一一对应，改配置先看 README 配置表，再回这里找 Java 字段。</p>
 *
 * <p>学习提示：很多 {@code *Ready()} 方法表示「开关开了且鉴权/路径齐全」，业务侧应先问 Ready 再调客户端。</p>
 *
 * <p>{@link #host} 一处改 IP：{@code napcat.wsUrl} / {@code monitor.url} 里的 {@code {host}} 会一起替换。
 * 覆盖顺序：命令行 {@code --host} → 环境变量 {@code FISHBOT_HOST} → JSON 顶层 {@code host}。</p>
 */
public final class AgentConfig {

    /**
     * 本机/内网/公网主机名或 IP，供 {@code {host}} 占位符展开。
     * 例：本机 {@code 127.0.0.1}、内网 {@code 172.24.42.183}、公网 {@code 39.96.75.192}。
     */
    public final String host;
    public final String wsUrl;
    public final String accessToken;

    public final String apiKey;
    public final String baseUrl;
    public final String model;
    public final double temperature;
    public final int maxTokens;
    public final int timeoutSeconds;

    public final String name;
    public final String systemPrompt;
    /** all | mention | prefix | mention_or_prefix | private_only */
    public final String triggerMode;
    /** 兼容旧配置，已不参与触发。 */
    public final String prefix;
    /** 群里被叫到这些名字时也触发（默认从 agent.name 拆分）。 */
    public final List<String> names;
    public final boolean replyPrivate;
    /** 每个群保留的最近聊天条数（短期上下文）。 */
    /** 群聊尾插上限；满则压缩为摘要种子。 */
    public final int groupContextLimit;
    /** 插话判定等短调用使用的最近群聊条数（主回复用全量尾插）。 */
    public final int groupContextPromptLimit;
    /** 群语境落盘目录。 */
    public final Path groupContextDir;
    /** 重启/重连后是否用 NapCat get_group_msg_history 回填。 */
    public final boolean historyBackfill;
    /** 普通状态下两次主动插话的最小间隔。 */
    public final long interjectCooldownMs;
    /** 活跃状态下两次主动插话的最小间隔。 */
    public final long activeInterjectCooldownMs;
    /** 被 @ / 叫名字后，活跃状态持续时长。 */
    public final long activeWindowMs;
    /** 普通期概率插话成功后进入的短活跃期。 */
    public final long shortActiveWindowMs;
    /** 非活跃时本地随机插话概率（0~1），不调 API 判定。 */
    public final double interjectProbability;
    /**
     * 每会话短期对话尾插上限（user/assistant 各算 1 条）。
     * 达到后压缩为摘要种子再继续尾插，以利于前缀缓存。
     */
    public final int historyLimit;
    public final long cooldownMs;
    public final boolean stripCqCodes;
    public final String fallbackReply;
    public final String userMessageTemplate;
    /** 主人 QQ 号列表。 */
    public final Set<Long> ownerIds;

    public final boolean memoryEnabled;
    public final Path memoryDir;
    public final int memoryMaxFacts;
    /** 主人的记忆条数上限，高于普通用户。 */
    public final int memoryOwnerMaxFacts;
    public final boolean memoryAutoExtract;
    /** 为 true 时仅对主人对话自动抽取长期记忆（省额度）。 */
    public final boolean memoryAutoExtractOwnersOnly;
    /** 已取消自动整理；保留字段仅为兼容旧配置，读取后不再使用。 */
    public final boolean memoryAutoConsolidate;

    public final boolean visionEnabled;
    /** 识图时使用的模型，官方推荐 deepseek-flash。 */
    public final String visionModel;
    public final int visionMaxImages;
    public final int visionDownloadTimeoutSeconds;

    /** 是否向本地 ApiMonitor 上报每次 API 调用（DeepSeek / 千问）。 */
    public final boolean monitorEnabled;
    /** ApiMonitor 接收地址，默认 http://127.0.0.1:8787/api/ingest */
    public final String monitorUrl;

    /** 定时提醒开关。 */
    public final boolean reminderEnabled;
    public final Path reminderDir;
    public final int reminderMaxPerUser;
    /** 单条提醒最长延迟（毫秒）。 */
    public final long reminderMaxDelayMs;

    /** 联网搜索开关（Agent Loop 的 web_search → 百炼 Qwen）。 */
    public final boolean searchEnabled;
    /** 百炼搜索模型，默认 qwen3.7-flash。 */
    public final String searchModel;
    /** 百炼 OpenAI 兼容 Base URL。 */
    public final String searchBaseUrl;
    /** 百炼 API Key；空则读 DASHSCOPE_API_KEY。 */
    public final String searchApiKey;
    /** Qwen search_strategy：turbo / max / agent。 */
    public final String searchStrategy;
    /** 联网 / 工具请求超时（秒）。 */
    public final int searchTimeoutSeconds;

    /** 本地 Agent Loop：模型 function-call → 本地执行工具 → 再请求。 */
    public final boolean agentLoopEnabled;
    /** Agent 主回复模型，默认 deepseek-flash。 */
    public final String agentLoopModel;
    /** 最大工具轮次（含最终回答那一步之前的调用）。 */
    public final int agentLoopMaxSteps;

    /** 豆包听说（ASR 2.0 标准版 + TTS）。 */
    public final boolean speechEnabled;
    /** 豆包语音 API Key（非方舟 ark-）；空则读 DOUBAO_API_KEY。 */
    public final String speechApiKey;
    /** ASR Resource-Id，默认 volc.seedasr.auc（2.0 标准版）。 */
    public final String speechAsrResourceId;
    /** ASR 轮询最长等待（秒）。 */
    public final int speechAsrTimeoutSeconds;
    /** TTS 模型（SeedTTS 3.0 路径用）；复刻音色走 openspeech 时作展示名。 */
    public final String speechTtsModel;
    /** TTS voice_id / speaker；空则不启用合成。S_ 开头为复刻音色。 */
    public final String speechVoiceId;
    /**
     * openspeech TTS Resource-Id；空则按音色推断：
     * {@code S_}/{@code icl_} → seed-icl-2.0，否则 seed-tts-2.0。
     */
    public final String speechTtsResourceId;
    /** Loop 工具 speak 软上限字数。 */
    public final int speechTtsMaxChars;
    /** 随机语音字数门槛：回复须短于此才参与掷概率；{@code 0}=不限制（仍受 ttsMaxChars 截断）。 */
    public final int speechRandomMaxChars;
    /** 随机语音概率（先判字数门槛再掷）。 */
    public final double speechRandomProbability;
    /** 语音相关 HTTP / get_record 超时（秒）。 */
    public final int speechTimeoutSeconds;
    /** S2S-O2.0 端到端实时语音（唱歌等）。 */
    public final boolean speechS2sEnabled;
    /**
     * S2S WebSocket 鉴权：控制台应用 App ID（Realtime 仍走 AppID+AccessKey，
     * 仅 speech.apiKey 往往会 403）。
     */
    public final String speechS2sAppId;
    /** S2S Access Token（与 App ID 成对）。 */
    public final String speechS2sAccessKey;
    /** S2S Resource-Id，默认 volc.speech.dialog。 */
    public final String speechS2sResourceId;
    /** S2S 模型号：1.2.1.1=O2.0（可唱歌），2.2.0.0=SC2.0。 */
    public final String speechS2sModel;
    /** S2S 音色，唱歌建议精品音色如 vv。 */
    public final String speechS2sSpeaker;
    /** O2.0 曲库唱歌开关。 */
    public final boolean speechS2sEnableMusic;
    /** 单次 S2S 会话最长等待（秒）。 */
    public final int speechS2sTimeoutSeconds;
    /**
     * S2S 唱歌输出音频安全上限（秒）：流式收到这么多就 FinishSession，防止账单失控。
     * 单次实际上限 = min(工具 maxSeconds, 本值)。
     */
    public final int speechS2sMaxAudioSeconds;
    /**
     * 工具未传 {@code maxSeconds} 时的默认目标时长（秒），仍受 {@link #speechS2sMaxAudioSeconds} 约束。
     */
    public final int speechS2sDefaultMaxAudioSeconds;

    /** 唱歌后是否经 RVC 换声（本机 Applio 或远程 Worker）。 */
    public final boolean rvcEnabled;
    /** {@code local}=本机 Applio；{@code remote}=HTTP 传到家宽 Worker。 */
    public final String rvcMode;
    /**
     * 远程 Worker URL 列表（DHCP/多网卡时可填多个，按序探测）。
     * {@link #rvcRemoteUrl} 为列表首项，兼容旧日志。
     */
    public final List<String> rvcRemoteUrls;
    /** 远程 Worker 主 URL（{@link #rvcRemoteUrls} 第一项）。 */
    public final String rvcRemoteUrl;
    /** 远程鉴权 Token（Bearer / X-Rvc-Token）；Worker 与 Bot 填同一值。 */
    public final String rvcRemoteToken;
    /** 本机 Worker 监听端口（仅跑 {@link fishbot.speech.RvcWorkerMain} 时用）。 */
    public final int rvcWorkerPort;
    /** Applio 环境的 python.exe（local / Worker）。 */
    public final Path rvcPythonPath;
    /** Applio 根目录（含 core.py）。 */
    public final Path rvcWorkDir;
    /** RVC 模型 .pth。 */
    public final Path rvcPthPath;
    /** RVC 特征 .index。 */
    public final Path rvcIndexPath;
    /** 音高提取：rmvpe / fcpe / crepe 等。 */
    public final String rvcF0Method;
    /** index 影响强度 0~1。 */
    public final double rvcIndexRate;
    /** 音高半音偏移。 */
    public final int rvcPitch;
    /** 单次推理/远程超时（秒）。 */
    public final int rvcTimeoutSeconds;
    /** RVC/传输失败时是否仍发送 S2S 原唱。 */
    public final boolean rvcFallbackOnFail;

    private AgentConfig(
            String host,
            String wsUrl,
            String accessToken,
            String apiKey,
            String baseUrl,
            String model,
            double temperature,
            int maxTokens,
            int timeoutSeconds,
            String name,
            String systemPrompt,
            String triggerMode,
            String prefix,
            List<String> names,
            boolean replyPrivate,
            int groupContextLimit,
            int groupContextPromptLimit,
            Path groupContextDir,
            boolean historyBackfill,
            long interjectCooldownMs,
            long activeInterjectCooldownMs,
            long activeWindowMs,
            long shortActiveWindowMs,
            double interjectProbability,
            int historyLimit,
            long cooldownMs,
            boolean stripCqCodes,
            String fallbackReply,
            String userMessageTemplate,
            Set<Long> ownerIds,
            boolean memoryEnabled,
            Path memoryDir,
            int memoryMaxFacts,
            int memoryOwnerMaxFacts,
            boolean memoryAutoExtract,
            boolean memoryAutoExtractOwnersOnly,
            boolean memoryAutoConsolidate,
            boolean visionEnabled,
            String visionModel,
            int visionMaxImages,
            int visionDownloadTimeoutSeconds,
            boolean monitorEnabled,
            String monitorUrl,
            boolean reminderEnabled,
            Path reminderDir,
            int reminderMaxPerUser,
            long reminderMaxDelayMs,
            boolean searchEnabled,
            String searchModel,
            String searchBaseUrl,
            String searchApiKey,
            String searchStrategy,
            int searchTimeoutSeconds,
            boolean agentLoopEnabled,
            String agentLoopModel,
            int agentLoopMaxSteps,
            boolean speechEnabled,
            String speechApiKey,
            String speechAsrResourceId,
            int speechAsrTimeoutSeconds,
            String speechTtsModel,
            String speechVoiceId,
            String speechTtsResourceId,
            int speechTtsMaxChars,
            int speechRandomMaxChars,
            double speechRandomProbability,
            int speechTimeoutSeconds,
            boolean speechS2sEnabled,
            String speechS2sAppId,
            String speechS2sAccessKey,
            String speechS2sResourceId,
            String speechS2sModel,
            String speechS2sSpeaker,
            boolean speechS2sEnableMusic,
            int speechS2sTimeoutSeconds,
            int speechS2sMaxAudioSeconds,
            int speechS2sDefaultMaxAudioSeconds,
            boolean rvcEnabled,
            String rvcMode,
            List<String> rvcRemoteUrls,
            String rvcRemoteToken,
            int rvcWorkerPort,
            Path rvcPythonPath,
            Path rvcWorkDir,
            Path rvcPthPath,
            Path rvcIndexPath,
            String rvcF0Method,
            double rvcIndexRate,
            int rvcPitch,
            int rvcTimeoutSeconds,
            boolean rvcFallbackOnFail) {
        this.host = host;
        this.wsUrl = wsUrl;
        this.accessToken = accessToken;
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.model = model;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.timeoutSeconds = timeoutSeconds;
        this.name = name;
        this.systemPrompt = systemPrompt;
        this.triggerMode = triggerMode;
        this.prefix = prefix;
        this.names = names;
        this.replyPrivate = replyPrivate;
        this.groupContextLimit = groupContextLimit;
        this.groupContextPromptLimit = groupContextPromptLimit;
        this.groupContextDir = groupContextDir;
        this.historyBackfill = historyBackfill;
        this.interjectCooldownMs = interjectCooldownMs;
        this.activeInterjectCooldownMs = activeInterjectCooldownMs;
        this.activeWindowMs = activeWindowMs;
        this.shortActiveWindowMs = shortActiveWindowMs;
        this.interjectProbability = interjectProbability;
        this.historyLimit = historyLimit;
        this.cooldownMs = cooldownMs;
        this.stripCqCodes = stripCqCodes;
        this.fallbackReply = fallbackReply;
        this.userMessageTemplate = userMessageTemplate;
        this.ownerIds = ownerIds;
        this.memoryEnabled = memoryEnabled;
        this.memoryDir = memoryDir;
        this.memoryMaxFacts = memoryMaxFacts;
        this.memoryOwnerMaxFacts = memoryOwnerMaxFacts;
        this.memoryAutoExtract = memoryAutoExtract;
        this.memoryAutoExtractOwnersOnly = memoryAutoExtractOwnersOnly;
        this.memoryAutoConsolidate = memoryAutoConsolidate;
        this.visionEnabled = visionEnabled;
        this.visionModel = visionModel;
        this.visionMaxImages = visionMaxImages;
        this.visionDownloadTimeoutSeconds = visionDownloadTimeoutSeconds;
        this.monitorEnabled = monitorEnabled;
        this.monitorUrl = monitorUrl;
        this.reminderEnabled = reminderEnabled;
        this.reminderDir = reminderDir;
        this.reminderMaxPerUser = reminderMaxPerUser;
        this.reminderMaxDelayMs = reminderMaxDelayMs;
        this.searchEnabled = searchEnabled;
        this.searchModel = searchModel;
        this.searchBaseUrl = searchBaseUrl;
        this.searchApiKey = searchApiKey;
        this.searchStrategy = searchStrategy;
        this.searchTimeoutSeconds = searchTimeoutSeconds;
        this.agentLoopEnabled = agentLoopEnabled;
        this.agentLoopModel = agentLoopModel;
        this.agentLoopMaxSteps = agentLoopMaxSteps;
        this.speechEnabled = speechEnabled;
        this.speechApiKey = speechApiKey;
        this.speechAsrResourceId = speechAsrResourceId;
        this.speechAsrTimeoutSeconds = speechAsrTimeoutSeconds;
        this.speechTtsModel = speechTtsModel;
        this.speechVoiceId = speechVoiceId;
        this.speechTtsResourceId = speechTtsResourceId;
        this.speechTtsMaxChars = speechTtsMaxChars;
        this.speechRandomMaxChars = speechRandomMaxChars;
        this.speechRandomProbability = speechRandomProbability;
        this.speechTimeoutSeconds = speechTimeoutSeconds;
        this.speechS2sEnabled = speechS2sEnabled;
        this.speechS2sAppId = speechS2sAppId;
        this.speechS2sAccessKey = speechS2sAccessKey;
        this.speechS2sResourceId = speechS2sResourceId;
        this.speechS2sModel = speechS2sModel;
        this.speechS2sSpeaker = speechS2sSpeaker;
        this.speechS2sEnableMusic = speechS2sEnableMusic;
        this.speechS2sTimeoutSeconds = speechS2sTimeoutSeconds;
        this.speechS2sMaxAudioSeconds = speechS2sMaxAudioSeconds;
        this.speechS2sDefaultMaxAudioSeconds = speechS2sDefaultMaxAudioSeconds;
        this.rvcEnabled = rvcEnabled;
        this.rvcMode = rvcMode;
        this.rvcRemoteUrls = rvcRemoteUrls == null || rvcRemoteUrls.isEmpty()
                ? List.of()
                : List.copyOf(rvcRemoteUrls);
        this.rvcRemoteUrl = this.rvcRemoteUrls.isEmpty() ? "" : this.rvcRemoteUrls.get(0);
        this.rvcRemoteToken = rvcRemoteToken;
        this.rvcWorkerPort = rvcWorkerPort;
        this.rvcPythonPath = rvcPythonPath;
        this.rvcWorkDir = rvcWorkDir;
        this.rvcPthPath = rvcPthPath;
        this.rvcIndexPath = rvcIndexPath;
        this.rvcF0Method = rvcF0Method;
        this.rvcIndexRate = rvcIndexRate;
        this.rvcPitch = rvcPitch;
        this.rvcTimeoutSeconds = rvcTimeoutSeconds;
        this.rvcFallbackOnFail = rvcFallbackOnFail;
    }

    /** 是否走远程 Worker（服务器 Bot 常用）。 */
    public boolean rvcRemote() {
        return "remote".equalsIgnoreCase(rvcMode == null ? "" : rvcMode.trim());
    }

    /** ASR：开了开关且有有效语音 API Key（拒绝 ark-）。 */
    public boolean speechAsrReady() {
        return speechEnabled && fishbot.speech.SpeechAuth.ready(this);
    }

    /** TTS：听就绪且填了 voiceId。 */
    public boolean speechTtsReady() {
        return speechAsrReady() && speechVoiceId != null && !speechVoiceId.isBlank();
    }

    /** S2S-O：已开开关，且具备 AppID+AccessKey（或仅有 apiKey 作弱兜底）。 */
    public boolean speechS2sReady() {
        if (!speechS2sEnabled || speechS2sSpeaker == null || speechS2sSpeaker.isBlank()
                || speechS2sModel == null || speechS2sModel.isBlank()) {
            return false;
        }
        boolean appAuth = speechS2sAppId != null && !speechS2sAppId.isBlank()
                && speechS2sAccessKey != null && !speechS2sAccessKey.isBlank();
        boolean keyAuth = fishbot.speech.SpeechAuth.ready(this);
        return appAuth || keyAuth;
    }

    public boolean speechS2sAppAuth() {
        return speechS2sAppId != null && !speechS2sAppId.isBlank()
                && speechS2sAccessKey != null && !speechS2sAccessKey.isBlank();
    }

    /**
     * 解析本轮唱歌硬上限：{@code requested<=0} 用默认时长；再夹到
     * {@code [5, speechS2sMaxAudioSeconds]}。时长意图由模型填工具参数，不在此做关键词匹配。
     */
    public int resolveS2sMaxAudioSeconds(long requested) {
        int ceil = Math.max(5, speechS2sMaxAudioSeconds);
        if (requested <= 0) {
            return Math.min(Math.max(5, speechS2sDefaultMaxAudioSeconds), ceil);
        }
        return (int) clamp(requested, 5, ceil);
    }

    public String resolvedS2sResourceId() {
        String raw = speechS2sResourceId == null ? "" : speechS2sResourceId.trim();
        return raw.isBlank() ? "volc.speech.dialog" : raw;
    }

    /** Bot 侧是否可发起 RVC（remote 只要求 URL；local 要求 Applio 文件齐全）。 */
    public boolean rvcReady() {
        if (!rvcEnabled) {
            return false;
        }
        if (rvcRemote()) {
            return rvcRemoteUrls != null && !rvcRemoteUrls.isEmpty();
        }
        return rvcLocalReady();
    }

    /** 本机 Applio CLI 是否可跑（Worker / local 模式）。 */
    public boolean rvcLocalReady() {
        return rvcPythonPath != null && Files.isRegularFile(rvcPythonPath)
                && rvcWorkDir != null && Files.isDirectory(rvcWorkDir)
                && Files.isRegularFile(rvcWorkDir.resolve("core.py"))
                && rvcPthPath != null && Files.isRegularFile(rvcPthPath)
                && rvcIndexPath != null && Files.isRegularFile(rvcIndexPath);
    }

    /** 复刻 / ICL 音色走 openspeech。 */
    public boolean speechCloneVoice() {
        if (speechVoiceId == null) {
            return false;
        }
        String v = speechVoiceId.trim();
        return v.startsWith("S_") || v.startsWith("icl_") || v.startsWith("ICL_");
    }

    /**
     * TTS Resource-Id：复刻音色默认 {@code seed-icl-2.0}（勿用旧的 {@code volc.seedicl.default}，易 45000030）。
     */
    public String resolvedTtsResourceId() {
        String raw = speechTtsResourceId == null ? "" : speechTtsResourceId.trim();
        if (speechCloneVoice()) {
            if (raw.isBlank()
                    || "volc.seedicl.default".equalsIgnoreCase(raw)
                    || raw.toLowerCase().contains("seedicl")) {
                return "seed-icl-2.0";
            }
            return raw;
        }
        if (!raw.isBlank()) {
            return raw;
        }
        return "seed-tts-2.0";
    }

    public boolean isOwner(long userId) {
        return userId > 0 && ownerIds.contains(userId);
    }

    /**
     * 人设（persona.txt）+ 可选主人/隐私附录（{@code config/prompts/owner-and-privacy.txt}，热加载）。
     */
    public String effectiveSystemPrompt() {
        if (ownerIds == null || ownerIds.isEmpty()) {
            return systemPrompt;
        }
        String owners = ownerIds.stream().map(String::valueOf).collect(Collectors.joining("、"));
        String appendix = fishbot.util.PromptTexts.fmt(
                "owner-and-privacy",
                "【主人】\n- 主人的 QQ 号是：" + owners
                        + "\n\n【隐私硬限制·必须遵守】\n- 主人隐私对其他人一律保密",
                "owners", owners);
        if (appendix == null || appendix.isBlank()) {
            return systemPrompt;
        }
        return systemPrompt + "\n\n" + appendix.trim();
    }

    /**
     * 从 JSON 文件加载；顶层对象大致对应：host / napcat / deepseek / agent / memory / vision /
     * monitor / reminder / search / agentLoop / speech / rvc。
     * 人设优先读 {@code agent.personaFile}，否则用 {@code agent.systemPrompt}。
     */
    public static AgentConfig load(Path configPath) throws IOException {
        return load(configPath, null);
    }

    /**
     * @param hostOverride 命令行 {@code --host}；非空时优先于环境变量与 JSON
     */
    public static AgentConfig load(Path configPath, String hostOverride) throws IOException {
        if (!Files.isRegularFile(configPath)) {
            throw new IOException("找不到配置文件：" + configPath.toAbsolutePath()
                    + "\n请先复制 config/agent.example.json → config/agent.json 并填写 API Key。");
        }
        String json = Files.readString(configPath, StandardCharsets.UTF_8);
        // 各大块用 getObject 取出后再按字段解析，避免一次正则扫整文件乱匹配
        String napcat = JsonUtil.getObject(json, "napcat");
        String deepseek = JsonUtil.getObject(json, "deepseek");
        String agent = JsonUtil.getObject(json, "agent");
        String memory = JsonUtil.getObject(json, "memory");
        String vision = JsonUtil.getObject(json, "vision");
        String monitor = JsonUtil.getObject(json, "monitor");
        String reminder = JsonUtil.getObject(json, "reminder");
        String search = JsonUtil.getObject(json, "search");
        String agentLoop = JsonUtil.getObject(json, "agentLoop");
        String speech = JsonUtil.getObject(json, "speech");
        String rvc = JsonUtil.getObject(json, "rvc");

        // 一处改 IP：wsUrl / monitor.url 里写 {host}，这里统一展开
        String host = firstNonBlank(
                hostOverride,
                System.getenv("FISHBOT_HOST"),
                JsonUtil.getString(json, "host"),
                "127.0.0.1");

        String wsUrl = applyHost(
                firstNonBlank(JsonUtil.getString(napcat, "wsUrl"), "ws://{host}:3001"),
                host);
        String accessToken = firstNonBlank(
                System.getenv("NAPCAT_ACCESS_TOKEN"),
                JsonUtil.getString(napcat, "accessToken"));

        String apiKey = firstNonBlank(
                System.getenv("DEEPSEEK_API_KEY"),
                JsonUtil.getString(deepseek, "apiKey"));
        if (apiKey.isBlank() || apiKey.contains("在此填入")) {
            throw new IOException("未配置 DeepSeek API Key。请在 config/agent.json 填写 deepseek.apiKey，"
                    + "或设置环境变量 DEEPSEEK_API_KEY。");
        }

        String baseUrl = firstNonBlank(JsonUtil.getString(deepseek, "baseUrl"), "https://api.deepseek.com");
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        String model = firstNonBlank(JsonUtil.getString(deepseek, "model"), "deepseek-flash");
        double temperature = JsonUtil.getDouble(deepseek, "temperature", 0.85);
        int maxTokens = (int) JsonUtil.getLong(deepseek, "maxTokens");
        if (maxTokens <= 0) {
            maxTokens = 1024;
        }
        int timeoutSeconds = (int) JsonUtil.getLong(deepseek, "timeoutSeconds");
        if (timeoutSeconds <= 0) {
            timeoutSeconds = 60;
        }

        String name = firstNonBlank(JsonUtil.getString(agent, "name"), "大肥鱼");
        String personaFile = firstNonBlank(JsonUtil.getString(agent, "personaFile"), "config/persona.txt");
        Path personaPath = resolvePath(configPath, personaFile);
        if (!Files.isRegularFile(personaPath)) {
            Path example = resolvePath(configPath, "config/persona.example.txt");
            if (!Files.isRegularFile(example)) {
                example = resolvePath(configPath, "persona.example.txt");
            }
            if (Files.isRegularFile(example)) {
                Files.createDirectories(personaPath.getParent() != null ? personaPath.getParent() : Path.of("."));
                Files.copy(example, personaPath);
            } else {
                throw new IOException("找不到人设文件：" + personaPath.toAbsolutePath());
            }
        }
        String systemPrompt = Files.readString(personaPath, StandardCharsets.UTF_8).trim();
        if (systemPrompt.isEmpty()) {
            throw new IOException("人设文件为空：" + personaPath.toAbsolutePath());
        }

        // 插话/工具/记忆等长文案：config/prompts/*.txt，运行中热加载
        Path promptsDir = resolvePath(configPath, "config/prompts");
        if (!Files.isDirectory(promptsDir)) {
            promptsDir = resolvePath(configPath, "prompts");
        }
        fishbot.util.PromptTexts.init(promptsDir);

        Set<Long> ownerIds = JsonUtil.getIdSet(agent, "ownerIds");
        // 主人说明 + 隐私硬限制改由 PromptTexts「owner-and-privacy」热加载拼进 effectiveSystemPrompt()

        String triggerMode = firstNonBlank(JsonUtil.getString(agent, "triggerMode"), "mention_or_name")
                .toLowerCase(Locale.ROOT);
        if (triggerMode.equals("mention_or_prefix") || triggerMode.equals("prefix")) {
            // 旧配置兼容：鱼开头触发已取消，统一按 @ / 叫名字处理
            triggerMode = "mention_or_name";
        }
        String prefix = firstNonBlank(JsonUtil.getString(agent, "prefix"), "鱼");
        List<String> names = new ArrayList<>(JsonUtil.getStringArray(agent, "names"));
        if (names.isEmpty()) {
            for (String part : name.split("[／/]")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty() && !names.contains(trimmed)) {
                    names.add(trimmed);
                }
            }
        }
        if (names.isEmpty()) {
            names.add(name);
        }
        // 默认 200：少做 group-compress（该调用几乎 0% 缓存命中）
        int groupContextLimit = (int) clamp(JsonUtil.getLong(agent, "groupContextLimit", 200), 10, 2000);
        int groupContextPromptLimit = (int) clamp(
                JsonUtil.getLong(agent, "groupContextPromptLimit", Math.min(20, groupContextLimit)),
                1, groupContextLimit);
        String groupContextDirRaw = firstNonBlank(JsonUtil.getString(agent, "groupContextDir"), "data/group-context");
        Path groupContextDir = resolvePath(configPath, groupContextDirRaw);
        boolean historyBackfill = JsonUtil.getBoolean(agent, "historyBackfill", true);
        long interjectCooldownMs = clamp(
                JsonUtil.getLong(agent, "interjectCooldownMs", 60_000L), 0L, 3_600_000L);
        long activeInterjectCooldownMs = clamp(
                JsonUtil.getLong(agent, "activeInterjectCooldownMs", 0L), 0L, 3_600_000L);
        long activeWindowMs = clamp(
                JsonUtil.getLong(agent, "activeWindowMs", 180_000L), 0L, 3_600_000L);
        long shortActiveWindowMs = clamp(
                JsonUtil.getLong(agent, "shortActiveWindowMs", 30_000L), 0L, activeWindowMs);
        double interjectProbability = clampDouble(
                JsonUtil.getDouble(agent, "interjectProbability", 0.30), 0.0, 1.0);
        boolean replyPrivate = JsonUtil.getBoolean(agent, "replyPrivate", true);
        int historyLimit = (int) JsonUtil.getLong(agent, "historyLimit");
        if (historyLimit <= 0) {
            historyLimit = 100;
        }
        historyLimit = (int) clamp(historyLimit, 4, 2000);
        long cooldownMs = JsonUtil.getLong(agent, "cooldownMs");
        if (cooldownMs < 0) {
            cooldownMs = 0;
        }
        boolean stripCqCodes = JsonUtil.getBoolean(agent, "stripCqCodes", true);
        String fallbackReply = firstNonBlank(
                JsonUtil.getString(agent, "fallbackReply"),
                "（脑子暂时短路了，稍后再叫我～）");
        String userMessageTemplate = firstNonBlank(
                JsonUtil.getString(agent, "userMessageTemplate"),
                "[{scene}][{role}] {sender}说：{text}");

        boolean memoryEnabled = JsonUtil.getBoolean(memory, "enabled", true);
        String memoryDirRaw = firstNonBlank(JsonUtil.getString(memory, "dir"), "data/memory");
        Path memoryDir = resolvePath(configPath, memoryDirRaw);
        int memoryMaxFacts = (int) JsonUtil.getLong(memory, "maxFacts");
        if (memoryMaxFacts <= 0) {
            memoryMaxFacts = 80;
        }
        int memoryOwnerMaxFacts = (int) clamp(
                JsonUtil.getLong(memory, "ownerMaxFacts", Math.max(memoryMaxFacts, 200)),
                memoryMaxFacts, 1000);
        boolean memoryAutoExtract = JsonUtil.getBoolean(memory, "autoExtract", true);
        // 现在默认所有人都能积累长期记忆，主人通过更高上限 + prompt 优先级体现
        boolean memoryAutoExtractOwnersOnly = JsonUtil.getBoolean(memory, "autoExtractOwnersOnly", false);
        boolean memoryAutoConsolidate = JsonUtil.getBoolean(memory, "autoConsolidate", false);

        boolean visionEnabled = JsonUtil.getBoolean(vision, "enabled", true);
        String visionModel = firstNonBlank(JsonUtil.getString(vision, "model"), "deepseek-flash");
        int visionMaxImages = (int) clamp(JsonUtil.getLong(vision, "maxImages", 3), 1, 8);
        int visionDownloadTimeoutSeconds = (int) clamp(
                JsonUtil.getLong(vision, "downloadTimeoutSeconds", 20), 5, 120);

        boolean monitorEnabled = JsonUtil.getBoolean(monitor, "enabled", true);
        String monitorUrl = applyHost(
                firstNonBlank(
                        System.getenv("API_MONITOR_URL"),
                        JsonUtil.getString(monitor, "url"),
                        "http://{host}:8787/api/ingest"),
                host);

        boolean reminderEnabled = JsonUtil.getBoolean(reminder, "enabled", true);
        String reminderDirRaw = firstNonBlank(JsonUtil.getString(reminder, "dir"), "data/reminders");
        Path reminderDir = resolvePath(configPath, reminderDirRaw);
        int reminderMaxPerUser = (int) clamp(JsonUtil.getLong(reminder, "maxPerUser", 20), 1, 100);
        long reminderMaxDelayMs = clamp(
                JsonUtil.getLong(reminder, "maxDelayMs", 7L * 24 * 3_600_000L),
                60_000L,
                30L * 24 * 3_600_000L);

        boolean searchEnabled = JsonUtil.getBoolean(search, "enabled", true);
        String searchModel = firstNonBlank(JsonUtil.getString(search, "model"), "qwen3.7-flash");
        String searchBaseUrl = firstNonBlank(
                JsonUtil.getString(search, "baseUrl"),
                "https://dashscope.aliyuncs.com/compatible-mode/v1");
        String searchApiKey = firstNonBlank(
                System.getenv("DASHSCOPE_API_KEY"),
                JsonUtil.getString(search, "apiKey"));
        String searchStrategy = firstNonBlank(JsonUtil.getString(search, "strategy"), "turbo");
        int searchTimeoutSeconds = (int) clamp(JsonUtil.getLong(search, "timeoutSeconds", 120), 30, 300);

        boolean agentLoopEnabled = JsonUtil.getBoolean(agentLoop, "enabled", true);
        String agentLoopModel = firstNonBlank(JsonUtil.getString(agentLoop, "model"), model, "deepseek-flash");
        int agentLoopMaxSteps = (int) clamp(JsonUtil.getLong(agentLoop, "maxSteps", 5), 1, 12);

        String speechApiKey = firstNonBlank(
                System.getenv("DOUBAO_API_KEY"),
                System.getenv("VOLC_SPEECH_API_KEY"),
                JsonUtil.getString(speech, "apiKey"));
        boolean speechEnabled = JsonUtil.getBoolean(speech, "enabled", !speechApiKey.isBlank());
        String speechAsrResourceId = firstNonBlank(
                JsonUtil.getString(speech, "asrResourceId"), "volc.seedasr.auc");
        int speechAsrTimeoutSeconds = (int) clamp(
                JsonUtil.getLong(speech, "asrTimeoutSeconds", 90), 15, 600);
        String speechTtsModel = firstNonBlank(
                JsonUtil.getString(speech, "ttsModel"), "doubao-seed-tts-3.0");
        String speechVoiceId = firstNonBlank(JsonUtil.getString(speech, "voiceId"));
        String speechTtsResourceId = firstNonBlank(JsonUtil.getString(speech, "ttsResourceId"));
        int speechTtsMaxChars = (int) clamp(JsonUtil.getLong(speech, "ttsMaxChars", 1000), 10, 2000);
        // 0 = 不限制字数门槛（仍受 ttsMaxChars 截断）
        int speechRandomMaxChars = (int) clamp(
                JsonUtil.getLong(speech, "randomMaxChars", 0), 0, 500);
        double speechRandomProbability = clampDouble(
                JsonUtil.getDouble(speech, "randomProbability", 0.20), 0.0, 1.0);
        int speechTimeoutSeconds = (int) clamp(
                JsonUtil.getLong(speech, "timeoutSeconds", 60), 10, 300);
        boolean speechS2sEnabled = JsonUtil.getBoolean(speech, "s2sEnabled", false);
        String speechS2sAppId = firstNonBlank(
                System.getenv("DOUBAO_APP_ID"),
                System.getenv("VOLC_APP_ID"),
                JsonUtil.getString(speech, "s2sAppId"),
                JsonUtil.getString(speech, "appId"));
        String speechS2sAccessKey = firstNonBlank(
                System.getenv("DOUBAO_ACCESS_KEY"),
                System.getenv("VOLC_ACCESS_KEY"),
                JsonUtil.getString(speech, "s2sAccessKey"),
                JsonUtil.getString(speech, "accessKey"),
                JsonUtil.getString(speech, "accessToken"));
        String speechS2sResourceId = firstNonBlank(
                JsonUtil.getString(speech, "s2sResourceId"), "volc.speech.dialog");
        String speechS2sModel = firstNonBlank(
                JsonUtil.getString(speech, "s2sModel"), "1.2.1.1");
        String speechS2sSpeaker = firstNonBlank(
                JsonUtil.getString(speech, "s2sSpeaker"),
                "zh_female_vv_jupiter_bigtts");
        boolean speechS2sEnableMusic = JsonUtil.getBoolean(speech, "s2sEnableMusic", true);
        int speechS2sTimeoutSeconds = (int) clamp(
                JsonUtil.getLong(speech, "s2sTimeoutSeconds", 90), 20, 300);
        int speechS2sMaxAudioSeconds = (int) clamp(
                JsonUtil.getLong(speech, "s2sMaxAudioSeconds", 60), 10, 180);
        int speechS2sDefaultMaxAudioSeconds = (int) clamp(
                JsonUtil.getLong(speech, "s2sDefaultMaxAudioSeconds", 15),
                5,
                speechS2sMaxAudioSeconds);

        boolean rvcEnabled = JsonUtil.getBoolean(rvc, "enabled", false);
        String rvcMode = firstNonBlank(JsonUtil.getString(rvc, "mode"), "local").toLowerCase(Locale.ROOT);
        if (!"remote".equals(rvcMode)) {
            rvcMode = "local";
        }
        List<String> rvcRemoteUrls = parseRvcRemoteUrls(rvc);
        String rvcRemoteToken = firstNonBlank(
                System.getenv("FISHBOT_RVC_TOKEN"),
                JsonUtil.getString(rvc, "remoteToken"));
        int rvcWorkerPort = (int) clamp(JsonUtil.getLong(rvc, "workerPort", 18765), 1, 65535);
        Path rvcWorkDir = resolvePath(configPath, firstNonBlank(
                JsonUtil.getString(rvc, "workDir"), "C:/Applio-main"));
        Path rvcPythonPath = resolvePath(configPath, firstNonBlank(
                JsonUtil.getString(rvc, "pythonPath"),
                rvcWorkDir.resolve("env/python.exe").toString()));
        Path rvcPthPath = resolvePath(configPath, firstNonBlank(
                JsonUtil.getString(rvc, "pthPath"),
                "C:/Program Files/Project/VS Code/ds_girl/my-project_200e_7600s.pth"));
        Path rvcIndexPath = resolvePath(configPath, firstNonBlank(
                JsonUtil.getString(rvc, "indexPath"),
                "C:/Program Files/Project/VS Code/ds_girl/my-project.index"));
        String rvcF0Method = firstNonBlank(JsonUtil.getString(rvc, "f0Method"), "rmvpe");
        double rvcIndexRate = clampDouble(JsonUtil.getDouble(rvc, "indexRate", 0.5), 0.0, 1.0);
        int rvcPitch = (int) clamp(JsonUtil.getLong(rvc, "pitch", 0), -24, 24);
        int rvcTimeoutSeconds = (int) clamp(JsonUtil.getLong(rvc, "timeoutSeconds", 600), 60, 3600);
        boolean rvcFallbackOnFail = JsonUtil.getBoolean(rvc, "fallbackOnFail", true);

        return new AgentConfig(
                host,
                wsUrl,
                accessToken,
                apiKey,
                baseUrl,
                model,
                temperature,
                maxTokens,
                timeoutSeconds,
                name,
                systemPrompt,
                triggerMode,
                prefix,
                List.copyOf(names),
                replyPrivate,
                groupContextLimit,
                groupContextPromptLimit,
                groupContextDir,
                historyBackfill,
                interjectCooldownMs,
                activeInterjectCooldownMs,
                activeWindowMs,
                shortActiveWindowMs,
                interjectProbability,
                historyLimit,
                cooldownMs,
                stripCqCodes,
                fallbackReply,
                userMessageTemplate,
                Set.copyOf(ownerIds),
                memoryEnabled,
                memoryDir,
                memoryMaxFacts,
                memoryOwnerMaxFacts,
                memoryAutoExtract,
                memoryAutoExtractOwnersOnly,
                memoryAutoConsolidate,
                visionEnabled,
                visionModel,
                visionMaxImages,
                visionDownloadTimeoutSeconds,
                monitorEnabled,
                monitorUrl,
                reminderEnabled,
                reminderDir,
                reminderMaxPerUser,
                reminderMaxDelayMs,
                searchEnabled,
                searchModel,
                searchBaseUrl,
                searchApiKey,
                searchStrategy,
                searchTimeoutSeconds,
                agentLoopEnabled,
                agentLoopModel,
                agentLoopMaxSteps,
                speechEnabled,
                speechApiKey,
                speechAsrResourceId,
                speechAsrTimeoutSeconds,
                speechTtsModel,
                speechVoiceId,
                speechTtsResourceId,
                speechTtsMaxChars,
                speechRandomMaxChars,
                speechRandomProbability,
                speechTimeoutSeconds,
                speechS2sEnabled,
                speechS2sAppId,
                speechS2sAccessKey,
                speechS2sResourceId,
                speechS2sModel,
                speechS2sSpeaker,
                speechS2sEnableMusic,
                speechS2sTimeoutSeconds,
                speechS2sMaxAudioSeconds,
                speechS2sDefaultMaxAudioSeconds,
                rvcEnabled,
                rvcMode,
                rvcRemoteUrls,
                rvcRemoteToken,
                rvcWorkerPort,
                rvcPythonPath,
                rvcWorkDir,
                rvcPthPath,
                rvcIndexPath,
                rvcF0Method,
                rvcIndexRate,
                rvcPitch,
                rvcTimeoutSeconds,
                rvcFallbackOnFail);
    }

    /** 相对路径优先按当前工作目录，其次按配置文件所在项目根解析。 */
    private static Path resolvePath(Path configPath, String relativeOrAbsolute) {
        if (relativeOrAbsolute == null || relativeOrAbsolute.isBlank()) {
            return Path.of(".");
        }
        String raw = relativeOrAbsolute.trim();
        // Linux 上 Path 不认 Windows 盘符为绝对路径，勿拼进项目目录变成 /opt/.../C:/Applio
        if (isWindowsDrivePath(raw) && !isWindowsOs()) {
            return Path.of(raw.replace('\\', '/'));
        }
        Path p = Path.of(raw);
        if (p.isAbsolute()) {
            return p;
        }
        if (Files.exists(p)) {
            return p.toAbsolutePath().normalize();
        }
        Path configDir = configPath.toAbsolutePath().getParent();
        if (configDir != null) {
            Path projectRoot = configDir.getFileName() != null
                    && "config".equalsIgnoreCase(configDir.getFileName().toString())
                    && configDir.getParent() != null
                    ? configDir.getParent()
                    : configDir;
            Path fromRoot = projectRoot.resolve(raw);
            if (Files.exists(fromRoot)) {
                return fromRoot.normalize();
            }
            Path fromConfigDir = configDir.resolve(Path.of(raw).getFileName());
            if (Files.exists(fromConfigDir)) {
                return fromConfigDir.normalize();
            }
            return fromRoot.normalize();
        }
        return p.toAbsolutePath().normalize();
    }

    private static boolean isWindowsOs() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }

    /** {@code C:/...} / {@code D:\...} */
    private static boolean isWindowsDrivePath(String s) {
        if (s.length() < 3) {
            return false;
        }
        char c0 = s.charAt(0);
        if (!((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z'))) {
            return false;
        }
        if (s.charAt(1) != ':') {
            return false;
        }
        char c2 = s.charAt(2);
        return c2 == '/' || c2 == '\\';
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clampDouble(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    /** 把 URL 模板里的 {@code {host}} / {@code {HOST}} 换成实际 IP。 */
    static String applyHost(String template, String host) {
        if (template == null || template.isBlank()) {
            return "";
        }
        String h = host == null || host.isBlank() ? "127.0.0.1" : host.trim();
        return template.replace("{host}", h).replace("{HOST}", h);
    }

    /**
     * 解析远程 RVC 地址：优先 {@code remoteUrls} 数组，再合并 {@code remoteUrl}
     *（支持逗号/分号分隔多个）。去重保序。
     */
    private static List<String> parseRvcRemoteUrls(String rvcJson) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String u : JsonUtil.getStringArray(rvcJson, "remoteUrls")) {
            addRemoteUrl(set, u);
        }
        String single = JsonUtil.getString(rvcJson, "remoteUrl");
        if (single != null && !single.isBlank()) {
            for (String part : single.split("[,;\\s]+")) {
                addRemoteUrl(set, part);
            }
        }
        return new ArrayList<>(set);
    }

    private static void addRemoteUrl(LinkedHashSet<String> set, String raw) {
        if (raw == null) {
            return;
        }
        String u = raw.trim();
        if (u.isEmpty()) {
            return;
        }
        set.add(u);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }
}
