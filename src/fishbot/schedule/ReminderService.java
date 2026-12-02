package fishbot.schedule;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fishbot.onebot.OneBotClient;
import fishbot.util.JsonUtil;

/**
 * 定时提醒服务。
 *
 * <h2>学习路径</h2>
 * <ol>
 *   <li>{@link #parse} — 一堆中文正则：相对（「五分钟后提醒」）/ 绝对（「晚上八点提醒」）</li>
 *   <li>{@link #schedule} — 写入 {@code reminders.json} + {@link ScheduledExecutorService}</li>
 *   <li>到点 {@link fishbot.onebot.OneBotClient#send} 推群/私聊</li>
 * </ol>
 *
 * <p>口令在 {@link fishbot.agent.FishAgent} 里优先于主对话处理，避免模型只嘴上答应却没真正计时。</p>
 */
public final class ReminderService {

    /**
     * @param afterVerb 「提醒/叫/喊」后面的原文，如「我睡觉」「李源尿尿」
     */
    public record Parsed(long delayMs, String delayLabel, String afterVerb) {
    }

    private static final String NUM = "(\\d{1,5}|[零〇一二两三四五六七八九十百千万两]+)";
    private static final String UNIT = "(秒|秒钟|分钟|分|小时|钟头|天|刻钟)";
    /** 被提醒人称谓（可空） */
    private static final String WHO = "(我|他|她|它|这位|那人)?";

    private static final Pattern HALF_HOUR = Pattern.compile(
            "^半(?:个)?小时(?:后)?(?:来)?(?:提醒|叫|喊)(.+)$",
            Pattern.DOTALL);
    /** 「两分半后提醒…」「一小时半后提醒…」 */
    private static final Pattern N_HALF_LATER = Pattern.compile(
            "^(?:过)?" + NUM + "\\s*" + UNIT + "半(?:钟)?(?:后)?(?:来)?(?:提醒|叫|喊)(.+)$",
            Pattern.DOTALL);
    /** 「50分钟后提醒…」或省略「后」的「50分钟提醒…」 */
    private static final Pattern N_LATER = Pattern.compile(
            "^(?:过)?" + NUM + "\\s*" + UNIT + "(?:后)?(?:来)?(?:提醒|叫|喊)(.+)$",
            Pattern.DOTALL);
    /**
     * 绝对钟点：下午两点 / 下午2点半 / 晚上8点30分 的时候提醒…
     */
    private static final Pattern CLOCK = Pattern.compile(
            "^(?:(今天|今晚|明天)\\s*)?(早上|上午|中午|下午|傍晚|晚上|凌晨)?\\s*"
                    + NUM + "\\s*点(?:整)?"
                    + "(?:\\s*(半)|\\s*" + NUM + "\\s*分)?"
                    + "(?:的时候|时)?\\s*(?:来)?(?:提醒|叫|喊)(.+)$",
            Pattern.DOTALL);

    /** 「提醒我半小时后…」「提醒他半个小时后…」 */
    private static final Pattern REMIND_HALF_HOUR = Pattern.compile(
            "^(?:来)?(?:提醒|叫|喊)\\s*" + WHO + "\\s*半(?:个)?小时(?:后)?(.+)$",
            Pattern.DOTALL);
    /** 「提醒我两分半后…」「提醒我一小时半后…」 */
    private static final Pattern REMIND_N_HALF = Pattern.compile(
            "^(?:来)?(?:提醒|叫|喊)\\s*" + WHO + "\\s*(?:过)?" + NUM + "\\s*" + UNIT
                    + "半(?:钟)?(?:后)?(.+)$",
            Pattern.DOTALL);
    /** 「提醒我两分钟后…」「提醒李源 50 分钟后…」（名字走 afterVerb 前缀匹配） */
    private static final Pattern REMIND_N_LATER = Pattern.compile(
            "^(?:来)?(?:提醒|叫|喊)\\s*" + WHO + "\\s*(?:过)?" + NUM + "\\s*" + UNIT
                    + "(?:后)?(.+)$",
            Pattern.DOTALL);
    private static final Pattern CANCEL_ALL = Pattern.compile("^(?:取消全部提醒|取消所有提醒|清空提醒)$");
    private static final Pattern CANCEL_ONE = Pattern.compile("^(?:取消提醒|删掉提醒)(?:\\s*(\\d+))?$");
    private static final Pattern LIST = Pattern.compile("^(?:我的提醒|查看提醒|提醒列表)$");

    private final Path storeFile;
    private final int maxPerUser;
    private final long maxDelayMs;
    private final OneBotClient oneBot;
    private final BiConsumer<String, String> logger;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "fish-reminder");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<String, Reminder> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ScheduledFuture<?>> futures = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong(System.currentTimeMillis());

    public ReminderService(
            Path storeDir,
            int maxPerUser,
            long maxDelayMs,
            OneBotClient oneBot,
            BiConsumer<String, String> logger) {
        this.storeFile = storeDir == null ? null : storeDir.resolve("reminders.json");
        this.maxPerUser = Math.max(1, maxPerUser);
        this.maxDelayMs = Math.max(60_000L, maxDelayMs);
        this.oneBot = oneBot;
        this.logger = logger != null ? logger : (l, m) -> {
        };
        if (storeDir != null) {
            try {
                Files.createDirectories(storeDir);
            } catch (IOException ignored) {
                // ignore
            }
        }
        load();
    }

    public void start() {
        long now = System.currentTimeMillis();
        for (Reminder r : List.copyOf(pending.values())) {
            if (r.fireAt() <= now) {
                fire(r.id());
            } else {
                scheduleFuture(r);
            }
        }
        log("info", "定时提醒已加载 " + pending.size() + " 条");
    }

    public void shutdown() {
        scheduler.shutdownNow();
        persist();
    }

    /**
     * 尝试从一句中文里解析出延迟与「提醒/叫/喊」后的正文。
     * 匹配顺序：半小时 → N 单位半 → N 单位后 → 钟点绝对时间；以及「提醒我…后」倒置语序。
     */
    public static Optional<Parsed> parse(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String t = text.trim();
        if (t.isEmpty()) {
            return Optional.empty();
        }
        // 时间在前
        Matcher half = HALF_HOUR.matcher(t);
        if (half.matches()) {
            return ofRelative(30 * 60_000L, "半小时", half.group(1));
        }
        Matcher nHalf = N_HALF_LATER.matcher(t);
        if (nHalf.matches()) {
            return ofAmountUnit(nHalf.group(1), nHalf.group(2), true, nHalf.group(3));
        }
        Matcher n = N_LATER.matcher(t);
        if (n.matches()) {
            return ofAmountUnit(n.group(1), n.group(2), false, n.group(3));
        }
        Matcher clock = CLOCK.matcher(t);
        if (clock.matches()) {
            return parseClock(clock);
        }
        // 「提醒…」在前，「时间」在中
        Matcher rh = REMIND_HALF_HOUR.matcher(t);
        if (rh.matches()) {
            return ofRelative(30 * 60_000L, "半小时", joinWhoContent(rh.group(1), rh.group(2)));
        }
        Matcher rnh = REMIND_N_HALF.matcher(t);
        if (rnh.matches()) {
            return ofAmountUnit(rnh.group(2), rnh.group(3), true, joinWhoContent(rnh.group(1), rnh.group(4)));
        }
        Matcher rn = REMIND_N_LATER.matcher(t);
        if (rn.matches()) {
            return ofAmountUnit(rn.group(2), rn.group(3), false, joinWhoContent(rn.group(1), rn.group(4)));
        }
        return Optional.empty();
    }

    /** 把「我」+「睡觉」拼成 afterVerb「我睡觉」，供后续解析对象。 */
    private static String joinWhoContent(String who, String content) {
        String w = who == null ? "" : who.trim();
        String c = content == null ? "" : content.trim();
        // 「后」可能被内容吃进开头时清掉；「的时候」同理
        c = c.replaceFirst("^(?:后|之后|的时候|时)[:：\\s]*", "").trim();
        if (w.isEmpty()) {
            return c;
        }
        if (c.isEmpty()) {
            return w;
        }
        return w + c;
    }

    private static Optional<Parsed> ofRelative(long ms, String label, String after) {
        String a = after == null ? "" : after.trim();
        a = a.replaceFirst("^(?:后|之后)[:：\\s]*", "").trim();
        if (a.isEmpty() || ms <= 0) {
            return Optional.empty();
        }
        return Optional.of(new Parsed(ms, label, a));
    }

    private static Optional<Parsed> ofAmountUnit(String amountRaw, String unit, boolean plusHalf, String after) {
        if (amountRaw == null || unit == null) {
            return Optional.empty();
        }
        long amount = parseAmount(amountRaw);
        if (amount <= 0) {
            return Optional.empty();
        }
        long ms;
        String label;
        if ("刻钟".equals(unit)) {
            if (plusHalf) {
                return Optional.empty(); // 「一刻半」少见，暂不支持
            }
            ms = amount * 15 * 60_000L;
            label = amount == 1 ? "一刻钟" : amount + "刻钟";
        } else {
            long base = toMillis(amount, unit);
            if (base <= 0) {
                return Optional.empty();
            }
            long half = plusHalf ? toMillis(1, unit) / 2 : 0L;
            // 「两分半」：2 分钟 + 30 秒；「一小时半」：1.5 小时
            ms = base + half;
            String baseLabel = Character.isDigit(amountRaw.charAt(0))
                    ? amount + unitLabel(unit)
                    : amountRaw + unitLabel(unit);
            label = plusHalf ? baseLabel + "半" : baseLabel;
        }
        return ofRelative(ms, label, after);
    }

    private static Optional<Parsed> parseClock(Matcher m) {
        String dayWord = m.group(1);      // 今天/今晚/明天
        String period = m.group(2);       // 下午/晚上…
        String hourRaw = m.group(3);
        String half = m.group(4);         // 半
        String minRaw = m.group(5);
        String after = m.group(6) == null ? "" : m.group(6).trim();
        long hourVal = parseAmount(hourRaw);
        if (after.isEmpty() || hourVal < 0 || hourVal > 24) {
            return Optional.empty();
        }
        int minute = 0;
        if (half != null && !half.isBlank()) {
            minute = 30;
        } else if (minRaw != null && !minRaw.isBlank()) {
            long mv = parseAmount(minRaw);
            if (mv < 0 || mv > 59) {
                return Optional.empty();
            }
            minute = (int) mv;
        }
        int hour24 = toHour24(period, (int) hourVal, dayWord);
        if (hour24 < 0 || hour24 > 23) {
            return Optional.empty();
        }
        LocalDateTime now = LocalDateTime.now(ZoneId.systemDefault());
        LocalDateTime target = now.withHour(hour24).withMinute(minute).withSecond(0).withNano(0);
        boolean tomorrow = "明天".equals(dayWord);
        if (tomorrow) {
            target = target.plusDays(1);
        } else if (!target.isAfter(now)) {
            target = target.plusDays(1);
        }
        long delayMs = Duration.between(now, target).toMillis();
        if (delayMs < 5_000L) {
            return Optional.empty();
        }
        String label = formatClockLabel(dayWord, period, hour24, minute, target, now);
        return Optional.of(new Parsed(delayMs, label, after));
    }

    private static int toHour24(String period, int hour, String dayWord) {
        if (hour == 24) {
            return 0;
        }
        if (hour < 0 || hour > 23) {
            return -1;
        }
        String p = period == null ? "" : period;
        if (p.isEmpty() && "今晚".equals(dayWord)) {
            p = "晚上";
        }
        return switch (p) {
            case "下午", "傍晚" -> hour < 12 ? hour + 12 : hour;
            case "晚上" -> {
                if (hour == 12) {
                    yield 0; // 晚上12点 → 0 点
                }
                yield hour < 12 ? hour + 12 : hour;
            }
            case "中午" -> hour == 12 ? 12 : (hour < 12 ? hour + 12 : hour);
            case "凌晨" -> hour == 12 ? 0 : hour;
            case "早上", "上午" -> hour == 12 ? 0 : hour;
            default -> hour; // 未写上下午：按 24 小时理解；1~12 也可当小时点
        };
    }

    private static String formatClockLabel(
            String dayWord, String period, int hour24, int minute, LocalDateTime target, LocalDateTime now) {
        StringBuilder sb = new StringBuilder();
        if (target.toLocalDate().equals(now.toLocalDate())) {
            sb.append("今天");
        } else if (target.toLocalDate().equals(now.toLocalDate().plusDays(1))) {
            sb.append("明天");
        }
        if (period != null && !period.isBlank()) {
            sb.append(period);
        } else if ("今晚".equals(dayWord)) {
            sb.append("晚上");
        }
        int h12 = hour24 % 12;
        if (h12 == 0) {
            h12 = 12;
        }
        sb.append(h12).append("点");
        if (minute == 30) {
            sb.append("半");
        } else if (minute > 0) {
            sb.append(minute).append("分");
        }
        return sb.toString();
    }

    /** 供外部清洗提醒正文。 */
    public static String cleanReminderContent(String raw) {
        return cleanContent(raw);
    }

    /** 解析阿拉伯或简易中文数字（1~9999 量级够用）。 */
    static long parseAmount(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        String s = raw.trim();
        if (s.chars().allMatch(Character::isDigit)) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException e) {
                return -1L;
            }
        }
        if ("两".equals(s) || "俩".equals(s)) {
            return 2L;
        }
        // 一刻钟单独走 unit；「一」=1
        long total = 0;
        long section = 0;
        long num = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int v = cnDigit(c);
            if (v >= 0) {
                num = v;
                continue;
            }
            long unit = switch (c) {
                case '十' -> 10L;
                case '百' -> 100L;
                case '千' -> 1000L;
                case '万' -> 10_000L;
                default -> -1L;
            };
            if (unit < 0) {
                return -1L;
            }
            if (unit == 10_000L) {
                section = (section + (num == 0 ? 1 : num)) * unit;
                total += section;
                section = 0;
                num = 0;
            } else {
                if (num == 0) {
                    num = 1;
                }
                section += num * unit;
                num = 0;
            }
        }
        total += section + num;
        return total > 0 ? total : -1L;
    }

    private static int cnDigit(char c) {
        return switch (c) {
            case '零', '〇' -> 0;
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }

    public static boolean isMetaCommand(String text) {
        if (text == null) {
            return false;
        }
        String t = text.trim();
        return CANCEL_ALL.matcher(t).matches()
                || CANCEL_ONE.matcher(t).matches()
                || LIST.matcher(t).matches();
    }

    public String handleMeta(String text, long groupId, long userId) {
        String t = text.trim();
        if (LIST.matcher(t).matches()) {
            return formatList(groupId, userId);
        }
        if (CANCEL_ALL.matcher(t).matches()) {
            int n = cancelAll(groupId, userId);
            return n <= 0 ? "你现在没有待办提醒欸" : "好，已取消你的 " + n + " 条提醒";
        }
        Matcher one = CANCEL_ONE.matcher(t);
        if (one.matches()) {
            String idx = one.group(1);
            if (idx == null || idx.isBlank()) {
                Reminder nearest = nearest(groupId, userId);
                if (nearest == null) {
                    return "你现在没有待办提醒欸";
                }
                cancel(nearest.id());
                return "好，已取消最近一条：「" + nearest.content() + "」";
            }
            List<Reminder> mine = listFor(groupId, userId);
            int i = Integer.parseInt(idx) - 1;
            if (i < 0 || i >= mine.size()) {
                return "没有第 " + idx + " 条提醒欸，先说「我的提醒」看看";
            }
            Reminder r = mine.get(i);
            cancel(r.id());
            return "好，已取消第 " + idx + " 条：「" + r.content() + "」";
        }
        return null;
    }

    /**
     * @param targetUserId 被提醒的人
     * @param creatorId    设置提醒的人（配额按此人计）
     */
    public Reminder schedule(
            long groupId,
            long targetUserId,
            String targetUserName,
            long creatorId,
            String creatorName,
            Parsed parsed,
            String content) {
        if (parsed.delayMs() < 5_000L) {
            throw new IllegalArgumentException("太近了，至少 5 秒后喔");
        }
        if (parsed.delayMs() > maxDelayMs) {
            throw new IllegalArgumentException("太远了，最多 "
                    + formatDuration(maxDelayMs) + " 内的提醒");
        }
        String body = cleanContent(content);
        if (body.isEmpty()) {
            throw new IllegalArgumentException("要提醒人家干什么呀？再说具体一点嘛～");
        }
        int mine = countCreatedBy(creatorId);
        if (mine >= maxPerUser) {
            throw new IllegalArgumentException("你设的待办提醒已经有 " + mine
                    + " 条啦，先「取消提醒」或等几条响完");
        }
        long now = System.currentTimeMillis();
        Reminder r = new Reminder(
                "r-" + seq.incrementAndGet(),
                groupId,
                targetUserId,
                targetUserName == null ? "" : targetUserName,
                creatorId,
                creatorName == null ? "" : creatorName,
                body,
                now + parsed.delayMs(),
                now,
                parsed.delayLabel());
        pending.put(r.id(), r);
        scheduleFuture(r);
        persist();
        return r;
    }

    public String confirmText(Reminder r) {
        if (r.creatorId() == r.userId()) {
            return "好～" + r.delayLabel() + "后提醒你" + r.content();
        }
        String who = r.userName() == null || r.userName().isBlank()
                ? String.valueOf(r.userId())
                : r.userName();
        return "好～" + r.delayLabel() + "后提醒" + who + r.content();
    }

    private void scheduleFuture(Reminder r) {
        long delay = Math.max(0L, r.fireAt() - System.currentTimeMillis());
        ScheduledFuture<?> old = futures.put(r.id(),
                scheduler.schedule(() -> fire(r.id()), delay, TimeUnit.MILLISECONDS));
        if (old != null) {
            old.cancel(false);
        }
    }

    private void fire(String id) {
        Reminder r = pending.remove(id);
        futures.remove(id);
        if (r == null) {
            return;
        }
        persist();
        try {
            deliver(r);
            log("info", "提醒已送达 " + r.userName() + "(" + r.userId() + ")：「" + r.content() + "」");
        } catch (Exception e) {
            log("warn", "提醒发送失败：" + e.getMessage());
        }
    }

    private void deliver(Reminder r) {
        String from = "";
        if (r.creatorId() > 0 && r.creatorId() != r.userId()) {
            String cn = r.creatorName() == null || r.creatorName().isBlank()
                    ? String.valueOf(r.creatorId())
                    : r.creatorName();
            from = cn + "让我";
        }
        String body = "叮～到点啦：" + r.content()
                + "（" + from + r.delayLabel() + "前说的）";
        if (r.groupId() > 0) {
            String msg = "["
                    + "{\"type\":\"at\",\"data\":{\"qq\":\"" + r.userId() + "\"}},"
                    + "{\"type\":\"text\",\"data\":{\"text\":\" " + JsonUtil.escape(body) + "\"}}"
                    + "]";
            oneBot.send("send_group_msg",
                    "{\"group_id\":" + r.groupId() + ",\"message\":" + msg + "}");
        } else {
            String msg = "[{\"type\":\"text\",\"data\":{\"text\":\""
                    + JsonUtil.escape(body) + "\"}}]";
            oneBot.send("send_private_msg",
                    "{\"user_id\":" + r.userId() + ",\"message\":" + msg + "}");
        }
    }

    public void cancel(String id) {
        pending.remove(id);
        ScheduledFuture<?> f = futures.remove(id);
        if (f != null) {
            f.cancel(false);
        }
        persist();
    }

    public int cancelAll(long groupId, long userId) {
        int n = 0;
        for (Reminder r : listFor(groupId, userId)) {
            cancel(r.id());
            n++;
        }
        return n;
    }

    public List<Reminder> listFor(long groupId, long userId) {
        List<Reminder> out = new ArrayList<>();
        for (Reminder r : pending.values()) {
            // 自己设的，或提醒自己的，都能看见/取消
            if (r.userId() != userId && r.creatorId() != userId) {
                continue;
            }
            if (groupId > 0 && r.groupId() != groupId) {
                continue;
            }
            out.add(r);
        }
        out.sort(Comparator.comparingLong(Reminder::fireAt));
        return out;
    }

    private Reminder nearest(long groupId, long userId) {
        List<Reminder> mine = listFor(groupId, userId);
        return mine.isEmpty() ? null : mine.get(0);
    }

    private int countCreatedBy(long creatorId) {
        int n = 0;
        for (Reminder r : pending.values()) {
            if (r.creatorId() == creatorId) {
                n++;
            }
        }
        return n;
    }

    private String formatList(long groupId, long userId) {
        List<Reminder> mine = listFor(groupId, userId);
        if (mine.isEmpty()) {
            return "你现在没有待办提醒欸";
        }
        StringBuilder sb = new StringBuilder("你的待办提醒：\n");
        long now = System.currentTimeMillis();
        for (int i = 0; i < mine.size(); i++) {
            Reminder r = mine.get(i);
            long left = Math.max(0L, r.fireAt() - now);
            String who;
            if (r.userId() == userId && r.creatorId() == userId) {
                who = "提醒你";
            } else if (r.userId() == userId) {
                who = "别人提醒你";
            } else {
                String tn = r.userName() == null || r.userName().isBlank()
                        ? String.valueOf(r.userId()) : r.userName();
                who = "提醒" + tn;
            }
            sb.append(i + 1).append(". ").append(who).append("：").append(r.content())
                    .append("（约 ").append(formatDuration(left)).append("后）\n");
        }
        sb.append("取消可用：取消提醒 / 取消提醒<id> / 取消全部提醒");
        return sb.toString().trim();
    }

    private static String cleanContent(String raw) {
        if (raw == null) {
            return "";
        }
        String c = raw.trim();
        c = c.replaceFirst("^[的地得]", "").trim();
        c = c.replaceAll("[。！？!?～~]+$", "").trim();
        return c;
    }

    private static long toMillis(long amount, String unit) {
        return switch (unit) {
            case "秒", "秒钟" -> amount * 1000L;
            case "分钟", "分" -> amount * 60_000L;
            case "小时", "钟头" -> amount * 3_600_000L;
            case "天" -> amount * 86_400_000L;
            default -> -1L;
        };
    }

    private static String unitLabel(String unit) {
        return switch (unit) {
            case "秒", "秒钟" -> "秒";
            case "分钟", "分" -> "分钟";
            case "小时", "钟头" -> "小时";
            case "天" -> "天";
            default -> unit;
        };
    }

    private static String formatDuration(long ms) {
        Duration d = Duration.ofMillis(Math.max(0L, ms));
        long days = d.toDays();
        long hours = d.toHours() % 24;
        long minutes = d.toMinutes() % 60;
        long seconds = d.getSeconds() % 60;
        if (days > 0) {
            return days + "天" + (hours > 0 ? hours + "小时" : "");
        }
        if (hours > 0) {
            return hours + "小时" + (minutes > 0 ? minutes + "分钟" : "");
        }
        if (minutes > 0) {
            return minutes + "分钟" + (seconds > 0 && minutes < 5 ? seconds + "秒" : "");
        }
        return Math.max(1, seconds) + "秒";
    }

    private void load() {
        if (storeFile == null || !Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            String json = Files.readString(storeFile, StandardCharsets.UTF_8);
            List<String> objs = JsonUtil.getObjectArray(json, "reminders");
            long now = System.currentTimeMillis();
            for (String obj : objs) {
                String id = JsonUtil.getString(obj, "id");
                long fireAt = JsonUtil.getLong(obj, "fireAt");
                if (id.isBlank() || fireAt <= 0) {
                    continue;
                }
                // 过期超过 1 小时的丢弃，避免重启刷屏；近 1 小时内过期的启动后立刻补发
                if (fireAt < now - 3_600_000L) {
                    continue;
                }
                long userId = JsonUtil.getLong(obj, "userId");
                long creatorId = JsonUtil.getLong(obj, "creatorId");
                if (creatorId <= 0) {
                    creatorId = userId;
                }
                String creatorName = JsonUtil.getString(obj, "creatorName");
                if (creatorName.isBlank()) {
                    creatorName = JsonUtil.getString(obj, "userName");
                }
                Reminder r = new Reminder(
                        id,
                        JsonUtil.getLong(obj, "groupId"),
                        userId,
                        JsonUtil.getString(obj, "userName"),
                        creatorId,
                        creatorName,
                        JsonUtil.getString(obj, "content"),
                        fireAt,
                        JsonUtil.getLong(obj, "createdAt"),
                        JsonUtil.getString(obj, "delayLabel"));
                if (r.userId() <= 0 || r.content().isBlank()) {
                    continue;
                }
                pending.put(r.id(), r);
                long sid = 0;
                try {
                    if (id.startsWith("r-")) {
                        sid = Long.parseLong(id.substring(2));
                    }
                } catch (NumberFormatException ignored) {
                    // ignore
                }
                if (sid > seq.get()) {
                    seq.set(sid);
                }
            }
        } catch (Exception e) {
            log("warn", "读取提醒落盘失败：" + e.getMessage());
        }
    }

    private synchronized void persist() {
        if (storeFile == null) {
            return;
        }
        try {
            Files.createDirectories(storeFile.getParent());
            StringBuilder sb = new StringBuilder();
            sb.append("{\n  \"reminders\": [\n");
            Iterator<Reminder> it = pending.values().stream()
                    .sorted(Comparator.comparingLong(Reminder::fireAt))
                    .iterator();
            boolean first = true;
            while (it.hasNext()) {
                Reminder r = it.next();
                if (!first) {
                    sb.append(",\n");
                }
                first = false;
                sb.append("    {\"id\":\"").append(JsonUtil.escape(r.id())).append("\"")
                        .append(",\"groupId\":").append(r.groupId())
                        .append(",\"userId\":").append(r.userId())
                        .append(",\"userName\":\"").append(JsonUtil.escape(r.userName())).append("\"")
                        .append(",\"creatorId\":").append(r.creatorId())
                        .append(",\"creatorName\":\"").append(JsonUtil.escape(r.creatorName())).append("\"")
                        .append(",\"content\":\"").append(JsonUtil.escape(r.content())).append("\"")
                        .append(",\"fireAt\":").append(r.fireAt())
                        .append(",\"createdAt\":").append(r.createdAt())
                        .append(",\"delayLabel\":\"").append(JsonUtil.escape(r.delayLabel())).append("\"}");
            }
            sb.append("\n  ]\n}\n");
            Files.writeString(storeFile, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log("warn", "提醒落盘失败：" + e.getMessage());
        }
    }

    private void log(String level, String message) {
        logger.accept(level, message);
    }
}
