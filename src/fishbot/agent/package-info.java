/**
 * 智能体层：配置、决策、工具。
 *
 * <ul>
 *   <li>{@link fishbot.agent.AgentConfig} — JSON 配置加载与校验</li>
 *   <li>{@link fishbot.agent.FishAgent} — 一条 QQ 消息从「要不要回」到「怎么回」</li>
 *   <li>{@link fishbot.agent.AgentTools} — Agent Loop 的 function-call 实现</li>
 * </ul>
 *
 * <p>学习重点：群触发分「@/叫名字 → 活跃窗 → 概率插话」三层，避免每条群消息都打 API。</p>
 */
package fishbot.agent;
