/**
 * 大模型 HTTP 客户端（OpenAI 兼容 Chat Completions）。
 *
 * <p>{@link fishbot.llm.DeepSeekClient} 有两条主路径：</p>
 * <ul>
 *   <li>{@code chat} — 单次补全（插话判定、压缩、记忆抽取等）</li>
 *   <li>{@code chatAgent} — 多轮工具循环，直到模型不再 function-call</li>
 * </ul>
 *
 * <p>拼装技巧：固定人设只放 {@code system}，可变内容塞本轮 {@code user}，便于 DeepSeek 前缀缓存。</p>
 */
package fishbot.llm;
