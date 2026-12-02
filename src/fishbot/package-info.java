/**
 * 大肥鱼 Bot 根包。
 *
 * <h2>整体数据流（建议按此顺序读代码）</h2>
 * <ol>
 *   <li>{@link fishbot.NapCatFishBot}：连 NapCat 正向 WebSocket，拆事件</li>
 *   <li>{@link fishbot.onebot.OneBotClient}：发消息 / 带 echo 的 API 请求</li>
 *   <li>{@link fishbot.agent.FishAgent}：触发策略、记忆、调模型、回 QQ</li>
 *   <li>{@link fishbot.llm.DeepSeekClient}：Chat Completions；可选 Agent Loop</li>
 *   <li>{@link fishbot.agent.AgentTools}：Loop 里本地执行的工具（搜索/说话/唱歌等）</li>
 * </ol>
 *
 * <p>配置入口：{@link fishbot.agent.AgentConfig#load} ← {@code config/agent.json}。</p>
 */
package fishbot;
