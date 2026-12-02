package fishbot.memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fishbot.util.JsonUtil;

/**
 * 长期事实小本本：按 key（通常 {@code user-<qq>}）落盘 JSON，重启不丢。
 *
 * <p>示例路径：{@code data/memory/user-2773715877.json}。
 * 写入有条数上限；主人可用更高 {@code memoryOwnerMaxFacts}（在 Agent 侧区分）。</p>
 */
public final class LongTermMemory {

    private static final Pattern FACT_OBJECT = Pattern.compile("\\{([^{}]*)\\}");

    private final Path dir;
    private final int maxFacts;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public LongTermMemory(Path dir, int maxFacts) {
        this.dir = dir;
        this.maxFacts = Math.max(1, maxFacts);
    }

    public Path dir() {
        return dir;
    }

    /**
     * 在已有 user-*.json 里按真名反查 QQ。
     * 优先事实中带「叫/名」且包含该名字的条目。
     */
    public long findUserIdByFactName(String name, Set<Long> excludeIds) {
        if (name == null || name.isBlank() || !Files.isDirectory(dir)) {
            return 0L;
        }
        String needle = name.trim();
        long weak = 0L;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "user-*.json")) {
            for (Path file : stream) {
                String fileName = file.getFileName().toString();
                long userId;
                try {
                    userId = Long.parseLong(fileName.substring("user-".length(), fileName.length() - 5));
                } catch (NumberFormatException e) {
                    continue;
                }
                if (excludeIds != null && excludeIds.contains(userId)) {
                    continue;
                }
                for (String fact : readFacts(userKey(userId))) {
                    if (!fact.contains(needle)) {
                        continue;
                    }
                    if (fact.contains("叫") || fact.contains("名") || fact.startsWith(needle)) {
                        return userId;
                    }
                    if (weak == 0L) {
                        weak = userId;
                    }
                }
            }
        } catch (IOException ignored) {
            return weak;
        }
        return weak;
    }

    public static String userKey(long userId) {
        return "user-" + userId;
    }

    public static String groupKey(long groupId) {
        return "group-" + groupId;
    }

    public List<String> list(String key) {
        return readFacts(key);
    }

    /** 写入一条事实；近义重复会合并更新。返回实际保存的文本。 */
    public String remember(String key, String fact, String source) throws IOException {
        return remember(key, fact, source, maxFacts);
    }

    /**
     * 以指定条数上限写入，主人可用更大的上限。
     * <p>返回实际保存文本；空串表示内容无效；{@code null} 表示已满且无法用近义覆盖腾位（不踢旧条）。</p>
     */
    public String remember(String key, String fact, String source, int limit) throws IOException {
        String cleaned = normalizeFact(fact);
        if (cleaned.isEmpty()) {
            return "";
        }
        int capped = Math.max(1, limit);
        synchronized (lockFor(key)) {
            List<String> facts = new ArrayList<>(readFacts(key));
            boolean replacedSimilar = false;
            for (int i = facts.size() - 1; i >= 0; i--) {
                if (similar(facts.get(i), cleaned)) {
                    facts.remove(i);
                    replacedSimilar = true;
                }
            }
            if (!replacedSimilar && facts.size() >= capped) {
                return null;
            }
            facts.add(cleaned);
            writeFacts(key, facts, source);
            return cleaned;
        }
    }

    /**
     * 按小本本展示序号删除（从 1 起）。成功返回被删文本；序号非法返回 {@code null}。
     */
    public String forgetByIndex(String key, int oneBasedIndex) throws IOException {
        synchronized (lockFor(key)) {
            List<String> facts = new ArrayList<>(readFacts(key));
            if (oneBasedIndex < 1 || oneBasedIndex > facts.size()) {
                return null;
            }
            String removed = facts.remove(oneBasedIndex - 1);
            writeFacts(key, facts, "forget-id");
            return removed;
        }
    }

    /** 按关键词删除（包含即删）。返回删掉的条数。 */
    public int forget(String key, String keyword) throws IOException {
        String needle = keyword == null ? "" : keyword.trim();
        if (needle.isEmpty()) {
            return 0;
        }
        synchronized (lockFor(key)) {
            List<String> facts = new ArrayList<>(readFacts(key));
            int before = facts.size();
            facts.removeIf(f -> f.contains(needle));
            writeFacts(key, facts, "forget");
            return before - facts.size();
        }
    }

    /** 清空某 key 下全部长期记忆。 */
    public int clear(String key) throws IOException {
        synchronized (lockFor(key)) {
            int n = readFacts(key).size();
            writeFacts(key, List.of(), "clear");
            return n;
        }
    }

    /** 合并多份记忆，去重后拼成可注入 system 的文本。 */
    @SafeVarargs
    public final String formatBlock(List<String>... groups) {
        return formatBlock(fishbot.util.PromptTexts.get("memory-title-default",
                        "【长期记忆】（这些是已确认要永久记住的事实，请遵守；不要编造未列出的记忆）"),
                groups);
    }

    /** 带自定义标题的版本：主人记忆可标注最高优先级。 */
    @SafeVarargs
    public final String formatBlock(String title, List<String>... groups) {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        if (groups != null) {
            for (List<String> g : groups) {
                if (g != null) {
                    all.addAll(g);
                }
            }
        }
        if (all.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(title).append('\n');
        int i = 1;
        for (String f : all) {
            sb.append(i++).append(". ").append(f).append('\n');
        }
        return sb.toString().trim();
    }

    /** 整表覆写（整理记忆用）。返回实际落盘列表。 */
    public List<String> replaceAll(String key, List<String> newFacts, String source, int limit) throws IOException {
        int capped = Math.max(1, limit);
        synchronized (lockFor(key)) {
            List<String> cleaned = new ArrayList<>();
            if (newFacts != null) {
                for (String f : newFacts) {
                    String n = normalizeFact(f);
                    if (!n.isEmpty() && !isEmptyFactPayload(n)) {
                        cleaned.add(n);
                    }
                }
            }
            cleaned = dedupe(cleaned);
            while (cleaned.size() > capped) {
                cleaned.remove(0);
            }
            writeFacts(key, cleaned, source == null ? "consolidate" : source);
            return List.copyOf(cleaned);
        }
    }

    /** targetUserId==0 表示记到发言人自己。 */
    public record TargetedFact(long targetUserId, String text) {
    }

    /**
     * 解析主人替别人记的协议：
     * TO:self / TO:123456
     * FACT:内容
     * 非法 qq 会落到 self。
     */
    public static List<TargetedFact> parseTargetedFacts(String modelOutput, Set<Long> allowedUserIds) {
        if (modelOutput == null || modelOutput.isBlank()) {
            return List.of();
        }
        String trimmed = modelOutput.trim();
        if (trimmed.equalsIgnoreCase("NONE") || isEmptyFactPayload(trimmed)) {
            return List.of();
        }
        List<TargetedFact> out = new ArrayList<>();
        Long pendingTo = null;
        boolean hasExplicitTo = false;
        for (String line : modelOutput.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || t.equalsIgnoreCase("NONE") || t.startsWith("```")) {
                continue;
            }
            if (t.regionMatches(true, 0, "TO:", 0, 3)) {
                hasExplicitTo = true;
                String dest = t.substring(3).trim();
                if (dest.equalsIgnoreCase("self") || dest.equals("自己") || dest.equals("主人")) {
                    pendingTo = 0L;
                } else {
                    try {
                        long qq = Long.parseLong(dest.replaceAll("[^0-9]", ""));
                        if (qq > 0 && (allowedUserIds == null || allowedUserIds.isEmpty()
                                || allowedUserIds.contains(qq))) {
                            pendingTo = qq;
                        } else {
                            pendingTo = 0L;
                        }
                    } catch (NumberFormatException e) {
                        pendingTo = 0L;
                    }
                }
                continue;
            }
            if (t.regionMatches(true, 0, "FACT:", 0, 5)) {
                String fact = normalizeFact(t.substring(5).trim());
                if (fact.length() >= 2 && !isEmptyFactPayload(fact) && !looksLikeModelScratchpad(fact)) {
                    long target = pendingTo == null ? 0L : pendingTo;
                    out.add(new TargetedFact(target, fact));
                    pendingTo = null;
                }
            }
        }
        if (out.isEmpty() && !hasExplicitTo) {
            for (String fact : parseFactListStrict(modelOutput, 2)) {
                out.add(new TargetedFact(0L, fact));
            }
        }
        if (out.size() > 2) {
            return out.subList(0, 2);
        }
        return out;
    }

    /** 从模型返回里尽量抠出事实字符串列表。优先 FACT: 行协议，其次兼容旧 JSON。 */
    public static List<String> parseFactList(String modelOutput) {
        return parseFactList(modelOutput, 2);
    }

    /**
     * 整理记忆专用：只认 {@code FACT:} 行，绝不把英文思考过程按行当成事实。
     * 没有合法 FACT 时返回空列表（调用方应保留原记忆）。
     */
    public static List<String> parseFactListStrict(String modelOutput, int maxLineFacts) {
        if (modelOutput == null || modelOutput.isBlank()) {
            return List.of();
        }
        String trimmed = modelOutput.trim();
        if (trimmed.equalsIgnoreCase("NONE") || isEmptyFactPayload(trimmed)) {
            return List.of();
        }
        List<String> lineFacts = new ArrayList<>();
        for (String line : modelOutput.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || t.equalsIgnoreCase("NONE") || t.startsWith("```")) {
                continue;
            }
            if (!t.regionMatches(true, 0, "FACT:", 0, 5)) {
                continue;
            }
            String fact = normalizeFact(t.substring(5).trim());
            if (fact.length() < 2 || isEmptyFactPayload(fact) || looksLikeModelScratchpad(fact)) {
                continue;
            }
            lineFacts.add(fact);
        }
        if (lineFacts.isEmpty()) {
            return List.of();
        }
        List<String> deduped = dedupe(lineFacts);
        if (maxLineFacts > 0 && deduped.size() > maxLineFacts) {
            return deduped.subList(0, maxLineFacts);
        }
        return deduped;
    }

    /**
     * flash 整理时常把英文推理泄漏成「事实」。
     * 例：Let me analyze… / Facts: / Could merge with…
     */
    public static boolean looksLikeModelScratchpad(String fact) {
        if (fact == null || fact.isBlank()) {
            return true;
        }
        String t = fact.trim();
        String lower = t.toLowerCase(Locale.ROOT);
        if (lower.equals("facts") || lower.equals("facts:") || lower.equals("fact") || lower.equals("fact:")) {
            return true;
        }
        if (lower.startsWith("let me ") || lower.startsWith("i need ") || lower.startsWith("need to ")
                || lower.contains("merge with") || lower.contains("could merge")
                || lower.contains("rule says") || lower.contains("identity-ish")
                || lower.contains("assistant's") || lower.contains("both about")
                || lower.contains("analyze the") || lower.contains("separate.")) {
            return true;
        }
        long han = t.codePoints().filter(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN).count();
        long letters = t.codePoints().filter(Character::isLetter).count();
        // 字母很多、汉字很少 → 多半是英文草稿
        return letters >= 24 && han * 3 < letters;
    }

    /** @param maxLineFacts FACT: 行协议最多保留几条；≤0 表示不截断。 */
    public static List<String> parseFactList(String modelOutput, int maxLineFacts) {
        if (modelOutput == null || modelOutput.isBlank()) {
            return List.of();
        }
        String s = modelOutput.trim();
        if (s.equalsIgnoreCase("NONE") || isEmptyFactPayload(s)) {
            return List.of();
        }

        List<String> lineFacts = new ArrayList<>();
        for (String line : modelOutput.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || t.equalsIgnoreCase("NONE") || t.startsWith("```")) {
                continue;
            }
            if (t.regionMatches(true, 0, "FACT:", 0, 5)) {
                String fact = normalizeFact(t.substring(5).trim());
                if (fact.length() >= 2 && !isEmptyFactPayload(fact) && !looksLikeModelScratchpad(fact)) {
                    lineFacts.add(fact);
                }
            }
        }
        if (!lineFacts.isEmpty()) {
            if (maxLineFacts > 0 && lineFacts.size() > maxLineFacts) {
                return dedupe(lineFacts.subList(0, maxLineFacts));
            }
            return dedupe(lineFacts);
        }

        // 去掉 ```json ... ```
        if (s.contains("```")) {
            int a = s.indexOf('[');
            int b = s.lastIndexOf(']');
            if (a >= 0 && b > a) {
                s = s.substring(a, b + 1);
            }
        }
        // 模型返回空数组 / 占位符时，不能把 "[]" 当成一条事实
        if (isEmptyFactPayload(s)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        // 兼容旧 JSON 字符串数组
        if (s.contains("[")) {
            int a = s.indexOf('[');
            int b = s.lastIndexOf(']');
            if (a >= 0 && b > a) {
                String arr = s.substring(a, b + 1);
                Matcher m = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"").matcher(arr);
                while (m.find()) {
                    String fact = JsonUtil.unescape(m.group(1)).trim();
                    if (!fact.isEmpty() && !isEmptyFactPayload(fact)
                            && !fact.equalsIgnoreCase("fact") && !fact.equalsIgnoreCase("text")
                            && !looksLikeModelScratchpad(fact)) {
                        out.add(normalizeFact(fact));
                    }
                }
                if (!out.isEmpty()) {
                    return dedupe(out);
                }
                // 对象数组：{"text":"..."}
                Matcher objs = FACT_OBJECT.matcher(arr);
                while (objs.find()) {
                    String text = JsonUtil.getString("{" + objs.group(1) + "}", "text");
                    if (text.isBlank()) {
                        text = JsonUtil.getString("{" + objs.group(1) + "}", "fact");
                    }
                    if (!text.isBlank() && !isEmptyFactPayload(text) && !looksLikeModelScratchpad(text)) {
                        out.add(normalizeFact(text));
                    }
                }
                if (!out.isEmpty()) {
                    return dedupe(out);
                }
            }
        }
        // 明显是 JSON 数组/对象但没解析出任何事实时，不要把原始 JSON 当成事实行
        if (s.startsWith("[") || s.startsWith("{")) {
            return dedupe(out);
        }
        // 退路：按行 "- xxx" / "1. xxx"（抽取用；整理请走 parseFactListStrict）
        for (String line : modelOutput.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("```")) {
                continue;
            }
            t = t.replaceFirst("^[-*•]\\s*", "");
            t = t.replaceFirst("^\\d+[.)、]\\s*", "");
            if (isEmptyFactPayload(t) || looksLikeModelScratchpad(t)) {
                continue;
            }
            t = normalizeFact(t);
            if (t.length() >= 2) {
                out.add(t);
            }
        }
        return dedupe(out);
    }

    /**
     * 模型返回的空数组 / 占位符不应被当成一条事实。
     * 例如：[]、[ ]、{}、null、无、（无）、[[,]]。
     */
    private static boolean isEmptyFactPayload(String value) {
        if (value == null) {
            return true;
        }
        String t = value.trim();
        if (t.isEmpty()) {
            return true;
        }
        String lower = t.toLowerCase(Locale.ROOT);
        if (lower.equals("[]") || lower.equals("{}") || lower.equals("null") || lower.equals("none")) {
            return true;
        }
        if (t.equals("无") || t.equals("（无）") || t.equals("(无)")) {
            return true;
        }
        // 纯括号 / 逗号 / 空白组成的占位符
        return t.matches("[\\[\\]{}(),，、\\s]+");
    }

    private List<String> readFacts(String key) {
        Path file = fileOf(key);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            List<String> facts = new ArrayList<>();
            Matcher m = Pattern.compile("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
            while (m.find()) {
                String text = JsonUtil.unescape(m.group(1)).trim();
                if (!text.isEmpty() && !isEmptyFactPayload(text)) {
                    facts.add(text);
                }
            }
            return facts;
        } catch (IOException e) {
            return List.of();
        }
    }

    private void writeFacts(String key, List<String> facts, String source) throws IOException {
        Files.createDirectories(dir);
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"key\": \"").append(JsonUtil.escape(key)).append("\",\n");
        sb.append("  \"updatedAt\": ").append(System.currentTimeMillis()).append(",\n");
        sb.append("  \"facts\": [\n");
        for (int i = 0; i < facts.size(); i++) {
            sb.append("    {\"text\":\"").append(JsonUtil.escape(facts.get(i)))
                    .append("\",\"source\":\"").append(JsonUtil.escape(source == null ? "manual" : source))
                    .append("\"}");
            if (i + 1 < facts.size()) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append("  ]\n}\n");
        Files.writeString(fileOf(key), sb.toString(), StandardCharsets.UTF_8);
    }

    private Path fileOf(String key) {
        String safe = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        return dir.resolve(safe + ".json");
    }

    private Object lockFor(String key) {
        return locks.computeIfAbsent(key, k -> new Object());
    }

    private static String normalizeFact(String fact) {
        if (fact == null) {
            return "";
        }
        String t = fact.replaceAll("\\s+", " ").trim();
        if (t.startsWith("记住") || t.startsWith("记得")) {
            t = t.replaceFirst("^记住[:：]?\\s*", "").replaceFirst("^记得[:：]?\\s*", "").trim();
        }
        if (t.length() > 200) {
            t = t.substring(0, 200);
        }
        return t;
    }

    private static boolean similar(String a, String b) {
        String x = a.toLowerCase(Locale.ROOT);
        String y = b.toLowerCase(Locale.ROOT);
        return x.equals(y) || x.contains(y) || y.contains(x);
    }

    private static List<String> dedupe(List<String> in) {
        Set<String> seen = new LinkedHashSet<>();
        for (String s : in) {
            if (s != null && !s.isBlank()) {
                seen.add(s);
            }
        }
        return new ArrayList<>(seen);
    }
}
