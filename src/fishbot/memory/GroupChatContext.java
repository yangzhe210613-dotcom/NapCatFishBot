package fishbot.memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fishbot.util.JsonUtil;

/**
 * 每个群的近期聊天流水（可落盘到 {@code data/group-context/}）。
 *
 * <p>用途：插话判定、主回复里的「群里最近在聊啥」。同样尾插 + 满了压摘要。
 * {@link #backfillFromHistoryJson} 配合重启后 {@code get_group_msg_history}。</p>
 */
public final class GroupChatContext {

    public record Message(long ts, long userId, String sender, String text, boolean toBot) {
    }

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    /** 摘要种子用的占位发送者。 */
    public static final String SUMMARY_SENDER = "摘要";

    private final int compressThreshold;
    private final Path persistDir;
    private final Map<Long, Deque<Message>> groups = new ConcurrentHashMap<>();
    private final Set<Long> backfilled = ConcurrentHashMap.newKeySet();
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();

    public GroupChatContext(int compressThreshold, Path persistDir) {
        this.compressThreshold = Math.max(10, compressThreshold);
        this.persistDir = persistDir;
        loadAll();
    }

    public int compressThreshold() {
        return compressThreshold;
    }

    public void add(long groupId, long userId, String sender, String text, boolean toBot) {
        add(groupId, System.currentTimeMillis(), userId, sender, text, toBot, true);
    }

    public void add(long groupId, long ts, long userId, String sender, String text, boolean toBot, boolean persist) {
        if (groupId <= 0 || text == null || text.isBlank()) {
            return;
        }
        String body = text.length() > 200 ? text.substring(0, 200) + "…" : text;
        String name = sender == null || sender.isBlank() ? String.valueOf(userId) : sender;
        long time = ts > 0 ? ts : System.currentTimeMillis();
        synchronized (lockFor(groupId)) {
            Deque<Message> queue = groups.computeIfAbsent(groupId, k -> new ArrayDeque<>());
            for (Message existing : queue) {
                if (existing.userId() == userId
                        && existing.text().equals(body)
                        && Math.abs(existing.ts() - time) < 2000) {
                    return;
                }
            }
            queue.addLast(new Message(time, userId, name, body, toBot));
            // 尾插：不 removeFirst；满额由上层压缩
            if (persist) {
                saveUnlocked(groupId, queue);
            }
        }
    }

    public boolean needsCompress(long groupId) {
        return size(groupId) >= compressThreshold;
    }

    public List<Message> snapshot(long groupId) {
        Deque<Message> queue = groups.get(groupId);
        if (queue == null) {
            return List.of();
        }
        synchronized (lockFor(groupId)) {
            return List.copyOf(queue);
        }
    }

    /** 压缩后替换为「摘要种子 + 可选保留尾部」。 */
    public void replaceAll(long groupId, List<Message> next, boolean persist) {
        if (groupId <= 0) {
            return;
        }
        synchronized (lockFor(groupId)) {
            Deque<Message> queue = groups.computeIfAbsent(groupId, k -> new ArrayDeque<>());
            queue.clear();
            if (next != null) {
                for (Message m : next) {
                    if (m != null && m.text() != null && !m.text().isBlank()) {
                        queue.addLast(m);
                    }
                }
            }
            if (persist) {
                saveUnlocked(groupId, queue);
            }
        }
    }

    public static Message summaryMessage(String summary, int compressedCount) {
        String body = fishbot.util.PromptTexts.fmt(
                "group-summary-template",
                "【群聊摘要】此前 " + compressedCount + " 条已压缩，请当作已知背景：\n"
                        + (summary == null ? "" : summary.trim()),
                "count", String.valueOf(compressedCount),
                "summary", summary == null ? "" : summary.trim());
        return new Message(System.currentTimeMillis(), 0L, SUMMARY_SENDER, body, false);
    }

    /** 用历史消息填充（通常来自 get_group_msg_history）。返回写入条数。 */
    public int seedFromHistory(long groupId, List<Message> history, boolean markBackfilled) {
        if (groupId <= 0 || history == null || history.isEmpty()) {
            return 0;
        }
        synchronized (lockFor(groupId)) {
            Deque<Message> queue = groups.computeIfAbsent(groupId, k -> new ArrayDeque<>());
            queue.clear();
            // 回填最多 compressThreshold 条（取最末一段），避免一次灌爆
            int from = Math.max(0, history.size() - compressThreshold);
            for (int i = from; i < history.size(); i++) {
                Message m = history.get(i);
                if (m.text() == null || m.text().isBlank()) {
                    continue;
                }
                String body = m.text().length() > 200 ? m.text().substring(0, 200) + "…" : m.text();
                queue.addLast(new Message(
                        m.ts() > 0 ? m.ts() : System.currentTimeMillis(),
                        m.userId(),
                        m.sender() == null || m.sender().isBlank() ? String.valueOf(m.userId()) : m.sender(),
                        body,
                        m.toBot()));
            }
            saveUnlocked(groupId, queue);
            if (markBackfilled) {
                backfilled.add(groupId);
            }
            return queue.size();
        }
    }

    public boolean needsHistoryBackfill(long groupId) {
        return !backfilled.contains(groupId) && size(groupId) < Math.max(5, compressThreshold / 5);
    }

    public void markBackfilled(long groupId) {
        backfilled.add(groupId);
    }

    public Set<Long> knownGroupIds() {
        return Set.copyOf(groups.keySet());
    }

    /** 输出缓冲内全部消息（尾插全量）。 */
    public String format(long groupId) {
        return format(groupId, Integer.MAX_VALUE);
    }

    /**
     * @param promptLimit 最多条数；插话判定用较小值省 token
     */
    /** 插话判定等短 Prompt：只取最近 {@code promptLimit} 条，省 token。 */
    public String format(long groupId, int promptLimit) {
        Deque<Message> queue = groups.get(groupId);
        if (queue == null) {
            return "";
        }
        List<Message> messages;
        synchronized (lockFor(groupId)) {
            messages = new ArrayList<>(queue);
        }
        if (messages.isEmpty()) {
            return "";
        }
        int limitForPrompt = Math.max(1, promptLimit);
        int from = Math.max(0, messages.size() - limitForPrompt);
        return renderBlock(
                fishbot.util.PromptTexts.get("group-header-record",
                        "【群聊记录】（从旧到新；只用来理解上下文，不要逐条回复）"),
                messages.subList(from, messages.size()));
    }

    /**
     * 主回复专用：固定摘要种子（若有）+ 自机器人上次发言之后的增量。
     * 避免每轮重贴全量群聊，降低前缀缓存未命中。
     *
     * @param botUserId 机器人 QQ；小于等于 0 时退化为「摘要 + 最近若干条」
     */
    /** 主回复用的群语境：尾插全量（含摘要种子），并标出谁是 Bot。 */
    public String formatForChat(long groupId, long botUserId) {
        Deque<Message> queue = groups.get(groupId);
        if (queue == null) {
            return "";
        }
        List<Message> messages;
        synchronized (lockFor(groupId)) {
            messages = new ArrayList<>(queue);
        }
        if (messages.isEmpty()) {
            return "";
        }

        List<Message> summaries = new ArrayList<>();
        int bodyStart = 0;
        while (bodyStart < messages.size() && isSummaryMessage(messages.get(bodyStart))) {
            summaries.add(messages.get(bodyStart));
            bodyStart++;
        }

        int lastBot = -1;
        if (botUserId > 0) {
            for (int i = messages.size() - 1; i >= bodyStart; i--) {
                if (messages.get(i).userId() == botUserId) {
                    lastBot = i;
                    break;
                }
            }
        }

        List<Message> delta;
        String header;
        if (lastBot >= 0) {
            delta = messages.subList(lastBot + 1, messages.size());
            header = fishbot.util.PromptTexts.get("group-header-incremental",
                    "【群聊增量】（摘要为背景；以下是你上次开口之后的新消息，从旧到新）");
        } else {
            // 尚未开过口：带摘要 + 正文（若过长只取末尾，避免首包炸 miss）
            List<Message> body = messages.subList(bodyStart, messages.size());
            int keep = Math.min(body.size(), 30);
            delta = body.subList(body.size() - keep, body.size());
            header = fishbot.util.PromptTexts.get("group-header-full",
                    "【群聊记录】（有摘要则在前；以下为近期消息，从旧到新；不要逐条回复）");
        }

        List<Message> out = new ArrayList<>(summaries.size() + delta.size());
        out.addAll(summaries);
        out.addAll(delta);
        if (out.isEmpty()) {
            return "";
        }
        return renderBlock(header, out);
    }

    private static boolean isSummaryMessage(Message m) {
        if (m == null) {
            return false;
        }
        if (SUMMARY_SENDER.equals(m.sender())) {
            return true;
        }
        String t = m.text();
        String marker = fishbot.util.PromptTexts.get("group-summary-marker", "【群聊摘要】");
        return t != null && t.startsWith(marker);
    }

    private static String renderBlock(String header, List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(header).append('\n');
        for (Message message : messages) {
            sb.append('[')
                    .append(TIME.format(Instant.ofEpochMilli(message.ts()).atZone(ZoneId.systemDefault())))
                    .append("] ");
            if (message.userId() > 0) {
                sb.append(message.sender()).append('(').append(message.userId()).append(')');
            } else {
                sb.append(message.sender());
            }
            sb.append("：").append(message.text());
            if (message.toBot()) {
                sb.append("（叫你）");
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    public int size(long groupId) {
        Deque<Message> queue = groups.get(groupId);
        if (queue == null) {
            return 0;
        }
        synchronized (lockFor(groupId)) {
            return queue.size();
        }
    }

    /** 最近出现过的群成员（userId → 最新名片），新到旧。 */
    public List<Message> recentMembers(long groupId) {
        Deque<Message> queue = groups.get(groupId);
        if (queue == null) {
            return List.of();
        }
        LinkedHashMap<Long, Message> uniq = new LinkedHashMap<>();
        synchronized (lockFor(groupId)) {
            List<Message> messages = new ArrayList<>(queue);
            for (int i = messages.size() - 1; i >= 0; i--) {
                Message m = messages.get(i);
                if (m.userId() <= 0) {
                    continue;
                }
                uniq.putIfAbsent(m.userId(), m);
            }
        }
        return new ArrayList<>(uniq.values());
    }

    /** 按群名片 / 昵称模糊匹配 QQ；排除 excludeIds。 */
    public long findUserIdByName(long groupId, String name, Set<Long> excludeIds) {
        if (name == null || name.isBlank()) {
            return 0L;
        }
        String needle = name.trim().toLowerCase(Locale.ROOT);
        long exact = 0L;
        long partial = 0L;
        for (Message m : recentMembers(groupId)) {
            if (excludeIds != null && excludeIds.contains(m.userId())) {
                continue;
            }
            String sender = m.sender() == null ? "" : m.sender().trim();
            if (sender.isEmpty()) {
                continue;
            }
            String lower = sender.toLowerCase(Locale.ROOT);
            if (lower.equals(needle)) {
                return m.userId();
            }
            if (exact == 0L && (lower.contains(needle) || needle.contains(lower))) {
                partial = m.userId();
                if (lower.equals(needle)) {
                    exact = m.userId();
                }
            }
        }
        return exact != 0L ? exact : partial;
    }

    /**
     * 从群聊原文里反查真名，例如有人说过「我叫李源」。
     * 优先匹配「我叫/我是/叫我 + 名字」。
     */
    public long findUserIdBySpokenName(long groupId, String name, Set<Long> excludeIds) {
        if (name == null || name.isBlank()) {
            return 0L;
        }
        String needle = name.trim();
        Deque<Message> queue = groups.get(groupId);
        if (queue == null) {
            return 0L;
        }
        List<Message> messages;
        synchronized (lockFor(groupId)) {
            messages = new ArrayList<>(queue);
        }
        long weak = 0L;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (m.userId() <= 0) {
                continue;
            }
            if (excludeIds != null && excludeIds.contains(m.userId())) {
                continue;
            }
            String text = m.text() == null ? "" : m.text();
            if (text.contains("我叫" + needle)
                    || text.contains("我是" + needle)
                    || text.contains("叫我" + needle)
                    || text.contains("名字是" + needle)) {
                return m.userId();
            }
            if (weak == 0L && text.contains(needle) && text.length() <= 40) {
                weak = m.userId();
            }
        }
        return weak;
    }

    /** 格式化给模型看的群成员名册。 */
    public String formatRoster(long groupId, long selfId, Set<Long> extraExclude) {
        StringBuilder sb = new StringBuilder();
        for (Message m : recentMembers(groupId)) {
            if (m.userId() == selfId) {
                continue;
            }
            if (extraExclude != null && extraExclude.contains(m.userId())) {
                continue;
            }
            sb.append("- ").append(m.sender()).append(" qq=").append(m.userId()).append('\n');
        }
        return sb.toString().trim();
    }

    /** 解析 get_group_msg_history 返回的 messages 数组。 */
    /** 把 NapCat {@code get_group_msg_history} 回包拆成 Message 列表。 */
    public static List<Message> parseHistoryMessages(String apiJson, long selfId, List<String> botNames) {
        String data = JsonUtil.getObject(apiJson, "data");
        String source = data.isEmpty() ? apiJson : data;
        List<String> objs = JsonUtil.getObjectArray(source, "messages");
        List<Message> out = new ArrayList<>();
        for (String obj : objs) {
            long userId = JsonUtil.getLong(obj, "user_id");
            long timeSec = JsonUtil.getLong(obj, "time");
            long ts = timeSec > 1_000_000_000_000L ? timeSec : timeSec * 1000L;
            String raw = JsonUtil.getString(obj, "raw_message");
            if (raw.isBlank()) {
                raw = stripMessageArray(obj);
            }
            String senderName = "";
            String sender = JsonUtil.getObject(obj, "sender");
            if (!sender.isEmpty()) {
                senderName = JsonUtil.getString(sender, "card");
                if (senderName.isBlank()) {
                    senderName = JsonUtil.getString(sender, "nickname");
                }
            }
            boolean toBot = false;
            if (selfId > 0 && raw.contains("[CQ:at,qq=" + selfId + "]")) {
                toBot = true;
            } else if (botNames != null) {
                for (String n : botNames) {
                    if (n != null && !n.isBlank() && raw.contains(n)) {
                        toBot = true;
                        break;
                    }
                }
            }
            if (!raw.isBlank()) {
                out.add(new Message(ts, userId, senderName, raw, toBot));
            }
        }
        if (out.size() >= 2 && out.get(0).ts() > out.get(out.size() - 1).ts()) {
            List<Message> reversed = new ArrayList<>(out.size());
            for (int i = out.size() - 1; i >= 0; i--) {
                reversed.add(out.get(i));
            }
            return reversed;
        }
        return out;
    }

    private static String stripMessageArray(String messageObj) {
        String asString = JsonUtil.getString(messageObj, "message");
        if (!asString.isBlank()) {
            return asString;
        }
        Matcher m = Pattern.compile("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(messageObj);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(JsonUtil.unescape(m.group(1)));
        }
        return sb.toString().trim();
    }

    private void loadAll() {
        if (persistDir == null) {
            return;
        }
        try {
            if (!Files.isDirectory(persistDir)) {
                return;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(persistDir, "g-*.json")) {
                for (Path file : stream) {
                    loadFile(file);
                }
            }
        } catch (IOException ignored) {
            // 启动时读失败不致命
        }
    }

    private void loadFile(Path file) {
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            long groupId = JsonUtil.getLong(json, "groupId");
            if (groupId <= 0) {
                String name = file.getFileName().toString();
                Matcher m = Pattern.compile("g-(\\d+)\\.json").matcher(name);
                if (m.matches()) {
                    groupId = Long.parseLong(m.group(1));
                }
            }
            if (groupId <= 0) {
                return;
            }
            List<String> objs = JsonUtil.getObjectArray(json, "messages");
            List<Message> loaded = new ArrayList<>();
            for (String obj : objs) {
                long ts = JsonUtil.getLong(obj, "ts");
                long userId = JsonUtil.getLong(obj, "userId");
                String sender = JsonUtil.getString(obj, "sender");
                String text = JsonUtil.getString(obj, "text");
                boolean toBot = JsonUtil.getBoolean(obj, "toBot", false);
                if (!text.isBlank()) {
                    loaded.add(new Message(ts, userId, sender, text, toBot));
                }
            }
            if (!loaded.isEmpty()) {
                seedFromHistory(groupId, loaded, false);
            }
        } catch (Exception ignored) {
            // skip bad file
        }
    }

    private void saveUnlocked(long groupId, Deque<Message> queue) {
        if (persistDir == null) {
            return;
        }
        try {
            Files.createDirectories(persistDir);
            List<Message> snapshot = new ArrayList<>(queue);
            StringBuilder sb = new StringBuilder();
            sb.append("{\n  \"groupId\": ").append(groupId).append(",\n  \"messages\": [\n");
            for (int i = 0; i < snapshot.size(); i++) {
                Message m = snapshot.get(i);
                sb.append("    {\"ts\":").append(m.ts())
                        .append(",\"userId\":").append(m.userId())
                        .append(",\"sender\":\"").append(JsonUtil.escape(m.sender()))
                        .append("\",\"text\":\"").append(JsonUtil.escape(m.text()))
                        .append("\",\"toBot\":").append(m.toBot()).append('}');
                if (i + 1 < snapshot.size()) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            sb.append("  ]\n}\n");
            Files.writeString(persistDir.resolve("g-" + groupId + ".json"), sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            // 落盘失败不影响主流程
        }
    }

    private Object lockFor(long groupId) {
        return locks.computeIfAbsent(groupId, k -> new Object());
    }
}
