package fishbot.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 短期对话轮次（内存，重启清空）。
 *
 * <p><b>尾插</b>：只往末尾 {@link #append}，不删改前缀，便于 DeepSeek 前缀缓存。
 * 满 {@code compressThreshold} 后由 {@link fishbot.agent.FishAgent} 压成摘要种子再
 * {@link #replaceAll}，之后继续尾插。</p>
 *
 * <p>别和 {@link LongTermMemory}（落盘事实）、{@link GroupChatContext}（群流水）搞混。</p>
 */
public final class ConversationMemory {

    public record Turn(String role, String content) {
    }

    private final int compressThreshold;
    private final Map<String, List<Turn>> sessions = new ConcurrentHashMap<>();

    public ConversationMemory(int compressThreshold) {
        // 至少能装下一轮 user+assistant；压缩阈值由配置决定（默认 100）
        this.compressThreshold = Math.max(4, compressThreshold);
    }

    public int compressThreshold() {
        return compressThreshold;
    }

    public synchronized List<Turn> snapshot(String sessionKey) {
        List<Turn> turns = sessions.get(sessionKey);
        if (turns == null || turns.isEmpty()) {
            return List.of();
        }
        return List.copyOf(turns);
    }

    public synchronized int size(String sessionKey) {
        List<Turn> turns = sessions.get(sessionKey);
        return turns == null ? 0 : turns.size();
    }

    /** 尾插一条；不删除旧消息。 */
    public synchronized void append(String sessionKey, String role, String content) {
        List<Turn> turns = sessions.computeIfAbsent(sessionKey, k -> new ArrayList<>());
        turns.add(new Turn(role, content));
    }

    public synchronized boolean needsCompress(String sessionKey) {
        return size(sessionKey) >= compressThreshold;
    }

    /** 压缩后用新列表整体替换（通常为摘要种子 2 条）。 */
    public synchronized void replaceAll(String sessionKey, List<Turn> next) {
        if (next == null || next.isEmpty()) {
            sessions.remove(sessionKey);
            return;
        }
        sessions.put(sessionKey, new ArrayList<>(next));
    }

    public synchronized void clear(String sessionKey) {
        sessions.remove(sessionKey);
    }
}
