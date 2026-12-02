# 大肥鱼 Bot

Java QQ 机器人：NapCat（OneBot 11 正向 WebSocket）+ DeepSeek Agent。零第三方 Maven 依赖。

```
QQ → NapCat → NapCatFishBot → DeepSeek / 豆包语音 / 百炼搜索
                │
                └─（可选）RVC：本机 Applio，或 HTTP 传到家宽 Worker 再回传
```

推荐部署：服务器跑 Bot + NapCat + ApiMonitor；家宽本机只跑 Applio + `run-rvc-worker.ps1`。

默认聊天与 Agent Loop 模型：`deepseek-flash`。

### 读代码从哪下手

IDE 打开包上的 `package-info.java` 有导读；建议顺序：

1. `fishbot.NapCatFishBot` — WS 收事件、回消息  
2. `fishbot.agent.FishAgent#maybeReply` — 触发 / 记忆口令 / 调模型  
3. `fishbot.llm.DeepSeekClient` — `chat` 与 `chatAgent`（工具循环）  
4. `fishbot.agent.AgentTools` — 搜索 / 说话 / 唱歌 / RVC  
5. `fishbot.memory.*` — 三类记忆别混（短期轮次 / 群流水 / 落盘事实）

---

## 快速开始

1. **准备配置**

```powershell
copy config\agent.example.json config\agent.json
copy config\persona.example.txt config\persona.txt
# 填写 deepseek.apiKey（或环境变量 DEEPSEEK_API_KEY）
```

2. **确认 NapCat** 已登录，正向 WS 已开（默认端口 `3001`；令牌与 `napcat.accessToken` 一致）。

3. **主机 IP（一处改）**  
   编辑 `config/agent.json` 顶层 `"host"`：本机 `127.0.0.1`、内网 `172.24.42.183`、公网 `39.96.75.192`。  
   `napcat.wsUrl` / `monitor.url` 写成 `ws://{host}:3001`、`http://{host}:8787/api/ingest`，会跟着变。  
   也可临时覆盖：`.\run.ps1 -BotHost 172.24.42.183` 或环境变量 `FISHBOT_HOST`。

4. **启动**

```powershell
.\run.ps1
# 或指定内网 / 公网
.\run.ps1 -BotHost 172.24.42.183
.\run.ps1 -BotHost 39.96.75.192
```

私聊默认直接回。群里 **@机器人** 或叫名字（`大肥鱼` / `鲸鱼娘` / `鱼`）会立刻回并进入活跃期。

人设改 `config/persona.txt`，保存后重启生效。

---

## 怎么触发回复

| 情况 | 行为 |
|---|---|
| 私聊 | 直接回 |
| 群里 @ / 叫到 `names` | 立刻回，进入活跃窗（默认 3 分钟） |
| 活跃期内其它消息 | 调 API 判断要不要接；成功回复会刷新活跃计时 |
| 非活跃 | 不调判定 API，只按本地概率插话（默认 10%） |

`triggerMode`：`mention_or_name`（默认）/ `mention` / `all` / `private_only`。  
旧值 `prefix`、`mention_or_prefix` 会自动当成 `mention_or_name`。

省额度：调低 `interjectProbability`，或加大 `interjectCooldownMs`。

---

## 功能说明

### 记忆

每人一份 `data/memory/user-<QQ>.json`，重启不丢。对话后可自动抽取事实。

| 你说 | 效果 |
|---|---|
| `记住：…` | 写入自己的长期记忆（一条条追加，不自动合并） |
| `你记得什么` / `小本本` | 列出**自己的**记忆（`1.` `2.` `3.`…；他人不可查看） |
| `删除记忆1` | 按小本本序号删除一条（也认 `删掉记忆` / `忘掉记忆`） |
| `忘掉：关键词` / `忘掉全部` | 按关键词删 / 清空 |
| `重置` | 只清短期对话，不动长期记忆 |

记满（达 `maxFacts` / 主人 `ownerMaxFacts`）时不再挤掉旧条，会提示：「当前记忆已达上限，请联系主人整理哦」。旧口令「整理记忆」已取消，会引导改用「删除记忆编号」。

**隐私**：每人只能看自己的小本本。群聊里：主人发言仍带完整小本本（须防当众泄露）；其他人只带本人记忆 + 主人「规矩/禁令」类条目（如拒绝恶意称呼），不含纯隐私档案。别人问主人星座等会按人设拒绝。私聊与群聊短期会话分开（`p:` / `g:`）。

**主人代记**（写入对方 JSON；仅主人可代查/代管）：

| 你说 | 效果 |
|---|---|
| `@某人 记住：…` / `记住李源：…` | 记到对方名下 |
| `你记得李源什么` | 查看对方记忆（普通人会被拒绝） |
| `@某人 删除记忆1` / `忘掉李源：…` | 按编号或关键词删对方条目 |

主人 QQ 写在 `agent.ownerIds`；主人记忆上限见 `memory.ownerMaxFacts`。

### 群语境

每个群保留近期聊天（`groupContextLimit`，默认 200），落盘 `data/group-context/`。  
重启后先读磁盘，再可选 `get_group_msg_history` 回填。主回复带摘要 + 增量；插话判定只用最近 `groupContextPromptLimit` 条。

### 定时提醒

落盘 `data/reminders/`，重启后续计；过期超过 1 小时不补发。

| 你说 | 效果 |
|---|---|
| `半小时后提醒我睡觉` | 到点 @ 并推送 |
| `50分钟提醒许廷龙请吃饭` | 「后」可省略 |
| `下午两点提醒…` | 绝对钟点（过了则明天） |
| `2分钟后提醒李源…` | 给别人设（名字或 @） |
| `我的提醒` | 列表 |
| `取消提醒` / `取消提醒<id>` / `取消全部提醒` | 取消 |

### Agent Loop 与联网

主回复默认走 Agent Loop：模型选工具 → 本地执行 → 再问模型，最多 `agentLoop.maxSteps` 步。

| 工具 | 用途 |
|---|---|
| `web_search` | 百炼 Qwen（`search.*` / `DASHSCOPE_API_KEY`） |
| `fetch_url` | DeepSeek Fetch |
| `speak` / `sing` | 豆包 TTS / S2S 唱歌（见下） |
| 记忆、提醒相关 | 本机读写 |

插话判定、压缩、记忆抽取仍是单次调用，不进 Loop。

### 识图

`vision.enabled` 开启后，消息里的图片/表情包用 `vision.model`（默认 `deepseek-flash`）理解。  
系统小黄脸没有真图，只会变成文字提示。群里建议 @ 或叫名字再发表情/图。

### 听说（豆包 ASR / TTS）

在 `speech` 填**豆包语音**控制台 API Key（或 `DOUBAO_API_KEY`）。**不要**用方舟 `ark-` Key。

- **ASR**：`volc.seedasr.auc`；私聊 / @·叫名字 / 活跃期的语音会转写  
- **TTS**：填 `voiceId`；`S_` / `icl_` 复刻默认 `seed-icl-2.0`  
- Loop 工具 `speak`；短回复可按概率只发语音（`randomMaxChars` / `randomProbability`）

### 唱歌（S2S）与 RVC

`sing` 工具：豆包 S2S-O2.0 唱歌 → 可选 RVC 换成克隆音色 → 发 QQ 语音（不跟文字）。

1. `speech.s2sEnabled=true`，填 `s2sAppId` + `s2sAccessKey`（与控制台应用成对）  
2. 推荐音色如 `zh_female_vv_jupiter_bigtts`，并开 `s2sEnableMusic`  
3. 时长：DeepSeek 填 `maxSeconds`（按用户意图估，非关键词匹配）；到点客户端流式截断并 `FinishSession`。安全顶 `s2sMaxAudioSeconds`（默认 60），未填时用 `s2sDefaultMaxAudioSeconds`（默认 15）  
4. RVC：装好 [Applio](https://github.com/IAHispano/Applio)（路径勿含空格，如 `C:\Applio-main`），`rvc.enabled=true`

**本机模式**（Bot 与 Applio 同机）：`rvc.mode=local`，填 `workDir` / `pythonPath` / `pthPath` / `indexPath`。

**远程模式**（服务器 Bot，家宽 Applio）：

| 机器 | 做什么 |
|---|---|
| 家宽 PC | 填好 Applio 路径与 `workerPort`（默认 18765）、`remoteToken`；运行 `.\run-rvc-worker.ps1`；路由器/穿透把端口暴露给服务器 |
| 服务器 Bot | `rvc.mode=remote`；IP 会变时用 `remoteUrls` 把几个地址都写上（会按序试，记住上次成功的）；`remoteToken` 与 Worker 相同；不必装 Applio |

本机 DHCP 换 IP（如 `10.113…` / `10.10…`）时，Worker 启动日志会打印当前候选 `http://IP:端口/rvc`，把常见几个都放进服务器 `remoteUrls` 即可。若 Bot 在公网云主机、PC 只有内网 10.x，需 frp / Tailscale 等穿透，单靠列 IP 连不上。

流程：`S2S → s2s-*.wav →（local 本机 / remote 上传 Worker）→ rvc-*.wav → NapCat`。  
RVC 推理失败或传输报错时，若 `fallbackOnFail=true`（默认）仍发送处理前的 S2S 原唱。

唱歌大文件用 `file://` 发给 NapCat。若 NapCat 在 **Docker**、Bot 在宿主机，必须把临时目录按**相同绝对路径**挂进容器，例如：

```yaml
volumes:
  - /opt/QQbot/NapCatFishBot/data/tmp-voice:/opt/QQbot/NapCatFishBot/data/tmp-voice
```

否则 NapCat 读不到文件，QQ 收不到语音。

---

## 配置项（`config/agent.json`）

按 JSON 区块分组；同区块字段挨在一起。完整示例见 `config/agent.example.json`。

| 区块 | 关键字段 | 说明 |
|---|---|---|
| （顶层） | `host` | 本机/内网/公网 IP；展开 `{host}`（也可用 `--host` / `FISHBOT_HOST`） |
| `napcat` | `wsUrl` / `accessToken` | NapCat 正向 WebSocket，建议 `ws://{host}:3001` |
| `deepseek` | `apiKey` / `baseUrl` | DeepSeek Key（或 `DEEPSEEK_API_KEY`）、API 地址 |
| `deepseek` | `model` / `temperature` / `maxTokens` / `timeoutSeconds` | 非 Loop 调用用的模型等；默认模型 `deepseek-flash` |
| `agent` | `name` / `personaFile` | 显示名、人设文件路径 |
| `agent` | `ownerIds` | 主人 QQ 列表，如 `[2773715877]`；记忆与 prompt 优先级最高 |
| `agent` | `triggerMode` | `mention_or_name`（默认）/ `mention` / `all` / `private_only` |
| `agent` | `names` | 群里叫到即触发；默认从 `name` 按 `／` 拆分 |
| `agent` | `replyPrivate` | 是否回复私聊，默认 `true` |
| `agent` | `groupContextLimit` | 群聊尾插上限（满则压缩），默认 `200` |
| `agent` | `groupContextPromptLimit` | 插话判定用的最近群聊条数，默认 `20` |
| `agent` | `groupContextDir` | 群语境落盘目录，默认 `data/group-context` |
| `agent` | `historyBackfill` | 重启后用 `get_group_msg_history` 回填，默认 `true` |
| `agent` | `interjectCooldownMs` | 非活跃随机插话最小间隔 |
| `agent` | `activeInterjectCooldownMs` | 活跃期插话最小间隔，默认 `0`（仍受 `cooldownMs`） |
| `agent` | `activeWindowMs` | @ / 叫名字后的活跃时长，默认 3 分钟 |
| `agent` | `shortActiveWindowMs` | 概率插话成功后的短活跃期，默认 30 秒 |
| `agent` | `interjectProbability` | 非活跃本地随机插话概率，默认 `0.3` |
| `agent` | `historyLimit` | 每会话短期对话尾插上限（满则压缩），默认 `100` |
| `agent` | `cooldownMs` | 同一会话最小回复间隔 |
| `agent` | `stripCqCodes` / `fallbackReply` | 是否剥 CQ、失败时的兜底句 |
| `agent` | `userMessageTemplate` | 用户消息模板；占位符 `{scene}` `{sender}` `{text}` `{user_id}` `{group_id}` |
| `memory` | `enabled` / `dir` / `maxFacts` | 长期记忆开关、目录、普通用户条数上限 |
| `memory` | `ownerMaxFacts` | 主人记忆上限，默认 `200` |
| `memory` | `autoExtract` | 对话后自动抽取事实 |
| `memory` | `autoExtractOwnersOnly` | 仅对主人自动抽取（默认 `false`） |
| `memory` | `autoConsolidate` | 已废弃（不再自动整理；默认 `false`） |
| `vision` | `enabled` / `model` | 识图；模型默认 `deepseek-flash` |
| `vision` | `maxImages` / `downloadTimeoutSeconds` | 单条最多几张图、下载超时 |
| `monitor` | `enabled` / `url` | 可选用量上报；建议 `http://{host}:8787/api/ingest`；默认关 |
| `reminder` | `enabled` / `dir` | 定时提醒；默认 `data/reminders` |
| `reminder` | `maxPerUser` / `maxDelayMs` | 每人待办上限、最长延迟（默认 7 天） |
| `search` | `enabled` / `model` | 联网开关；默认 `qwen3.7-flash` |
| `search` | `baseUrl` / `apiKey` / `strategy` | 百炼地址、Key（或 `DASHSCOPE_API_KEY`）、`turbo`/`max`/`agent` |
| `search` | `timeoutSeconds` | 联网/工具超时，默认 120s |
| `agentLoop` | `enabled` / `model` / `maxSteps` | Agent 循环；默认开；模型默认 `deepseek-flash`；步数默认 5 |
| `speech` | `enabled` / `apiKey` | 豆包**语音** Key（勿用 `ark-`）；或 `DOUBAO_API_KEY` |
| `speech` | `asrResourceId` / `asrTimeoutSeconds` | 默认 `volc.seedasr.auc`（ASR 2.0 标准版） |
| `speech` | `ttsModel` / `voiceId` / `ttsResourceId` | TTS；`S_` 复刻默认 `seed-icl-2.0` |
| `speech` | `ttsMaxChars` / `randomMaxChars` / `randomProbability` | speak 软上限；随机语音字数门槛（`0`=不限）与概率（默认 `0.2`） |
| `speech` | `timeoutSeconds` | 语音相关 HTTP / get_record 超时 |
| `speech` | `s2sEnabled` / `s2sAppId` / `s2sAccessKey` | S2S 唱歌开关与 App 鉴权（成对填写） |
| `speech` | `s2sResourceId` / `s2sModel` / `s2sSpeaker` | 默认 `volc.speech.dialog`、`1.2.1.1`、vv 类音色 |
| `speech` | `s2sEnableMusic` / `s2sTimeoutSeconds` | 曲库唱歌、单次会话超时 |
| `speech` | `s2sMaxAudioSeconds` / `s2sDefaultMaxAudioSeconds` | 唱歌输出安全上限（默认 60s）与工具未填 `maxSeconds` 时的默认目标（默认 15s）；到点流式 `FinishSession` |
| `rvc` | `enabled` / `mode` | 换声开关；`local`（默认）或 `remote` |
| `rvc` | `remoteUrls` | Worker URL 列表；多地址时失败自动换下一个。单地址也可用旧字段 `remoteUrl` |
| `rvc` | `remoteToken` / `workerPort` | 鉴权（或 `FISHBOT_RVC_TOKEN`）、本机 Worker 监听端口 |
| `rvc` | `workDir` / `pythonPath` | Applio（local / Worker）；路径勿含空格 |
| `rvc` | `pthPath` / `indexPath` | 模型 `.pth` 与 `.index` |
| `rvc` | `f0Method` / `indexRate` / `pitch` | 默认 `rmvpe`、index 强度、音高半音 |
| `rvc` | `timeoutSeconds` / `fallbackOnFail` | 推理/传输超时；失败是否发 S2S 原唱（默认 `true`） |

---

## 项目结构

```
NapCatFishBot/
├── src/fishbot/
│   ├── NapCatFishBot.java   # 入口
│   ├── agent/               # FishAgent、配置、工具
│   ├── llm/                 # DeepSeek
│   ├── memory/              # 会话 / 群语境 / 长期记忆
│   ├── onebot/              # OneBot 客户端
│   ├── media/               # CQ 媒体、识图
│   ├── schedule/            # 提醒
│   ├── search/              # 百炼搜索
│   ├── speech/              # ASR / TTS / S2S / RVC
│   ├── monitor/             # 可选用量上报
│   └── util/
├── config/                  # agent.json、persona.txt、prompts/（热加载文案）
├── data/                    # 运行时数据（记忆、群语境、提醒、临时语音、logs 近 30 天）
├── out/                     # 编译输出
├── run.ps1                           # 编译并运行 Bot
├── run-rvc-worker.ps1                # RVC Worker 前台（会占命令行）
├── run-rvc-worker-background.ps1     # RVC Worker 后台无窗口
├── install-rvc-worker-autostart.ps1  # 登录自启（计划任务）
├── uninstall-rvc-worker-autostart.ps1
└── README.md
```


启动 Bot：`.\run.ps1`。家宽 Worker：`.\run-rvc-worker.ps1`（前台）或 `.\run-rvc-worker-background.ps1`（无窗口进程）。  
开机自启 Worker：`.\install-rvc-worker-autostart.ps1`（计划任务 AtLogOn）；卸载：`.\uninstall-rvc-worker-autostart.ps1`。  
Worker 日志：`C:\log\RVC Worker\rvc-worker-*.log`（每步带时间戳）；临时 wav：`C:\tmp\RVC Worker\tmp-rvc-worker`。若走 Tailscale，请同时开 Tailscale 开机自启。

提示词热加载：`config/prompts/*.txt`（插话判定、本轮提示、工具说明、记忆标题、S2S 唱歌人设、主人/隐私附录等）。  
改这些 txt **不必重启 Bot**（约 2 秒内生效）；`agent.json` / `persona.txt` 仍需重启。占位符如 `{owners}` `{cap}` `{name}` 见文件内原文。

可选监控：先跑 `..\ApiMonitor\run.ps1`，再把 `monitor.enabled` 设为 `true`。
面板会按产品展示：DeepSeek **4.1 Flash**、千问 **3.7 Flash**、豆包 **声音复刻 2.0 / 录音文件识别 2.0 / 端到端实时语音**（豆包按官方后付费字符/时长估价）。

---

## 排错

| 现象 | 处理 |
|---|---|
| 缺少 API Key | 填 `deepseek.apiKey` 或设 `DEEPSEEK_API_KEY` |
| `ConnectException` | NapCat / 3001 WS 未开，或令牌不对 |
| 群里不说话 | 先 @ 或叫名字；非活跃看概率与冷却 |
| DeepSeek 401/402 | Key 无效或欠费 |
| ASR/TTS `Invalid X-Api-Key` | 换成豆包语音 Key，不要用 `ark-` |
| S2S 403 | 检查 `s2sAppId` + `s2sAccessKey` |
| RVC 失败 / 路径含空格 | Applio 放到如 `C:\Applio-main`；看 `rvc.*` 路径；remote 查 Worker `/health` 与 `remoteUrl` |
| 远程 RVC 超时/连不上 | 穿透或防火墙放行 `workerPort`；加大 `timeoutSeconds`；`fallbackOnFail` 会发原唱 |
| 想换模型 | 改 `deepseek.model` 与 `agentLoop.model`（以官网为准） |
