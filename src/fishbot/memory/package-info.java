/**
 * 三类「记忆」，别混：
 *
 * <ul>
 *   <li>{@link fishbot.memory.ConversationMemory} — 每会话短期对话轮次（内存；利于前缀缓存的尾插）</li>
 *   <li>{@link fishbot.memory.GroupChatContext} — 群聊流水（可落盘、可历史回填）</li>
 *   <li>{@link fishbot.memory.LongTermMemory} — 按用户落盘的事实小本本（重启不丢）</li>
 * </ul>
 */
package fishbot.memory;
