package fishbot.util;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 终端日志 + 落盘到 {@code data/logs/fishbot-yyyy-MM-dd.log}。
 * <p>日志文件固定 UTF-8。终端编码按当前控制台代码页自动选：
 * Cursor/{@code chcp 65001} → UTF-8；默认中文 CMD → GBK，两边都不乱码。</p>
 * 启动时、以及跨天换日志文件时清理超过保留天数的旧文件。
 * 并 tee {@link System#out}/{@link System#err}，把 Agent Loop 等直接 println 的行一并写入。
 */
public final class BotLog {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern CHCP_CODE = Pattern.compile("(\\d{3,5})");

    /** 控制台编码：跟当前终端代码页走（不是死盯系统默认 GBK）。 */
    private static final Charset CONSOLE_CS = consoleCharset();
    private static final PrintStream CONSOLE =
            new PrintStream(new FileOutputStream(FileDescriptor.out), true, CONSOLE_CS);

    private static final Object LOCK = new Object();
    private static Path logDir = Path.of("data", "logs");
    private static String filePrefix = "fishbot";
    private static int retainDays = 30;
    private static String openDay = "";
    private static Path openFile;
    private static boolean teeInstalled;

    private BotLog() {
    }

    /**
     * @param dir        日志目录，默认 {@code data/logs}
     * @param retainDays 保留最近 N 天（含今天），至少 1
     */
    public static void init(Path dir, int retainDays) {
        init(dir, retainDays, "fishbot");
    }

    /**
     * @param filePrefix 日志文件名前缀，如 {@code fishbot} → {@code fishbot-yyyy-MM-dd.log}
     */
    public static void init(Path dir, int retainDays, String filePrefix) {
        synchronized (LOCK) {
            if (dir != null) {
                logDir = dir;
            }
            if (filePrefix != null && !filePrefix.isBlank()) {
                BotLog.filePrefix = filePrefix.trim();
            }
            BotLog.retainDays = Math.max(1, retainDays);
            openDay = "";
            openFile = null;
            try {
                Files.createDirectories(logDir);
            } catch (IOException e) {
                CONSOLE.println(stampPrefix() + "[大肥鱼] 警告：无法创建日志目录 " + logDir + "：" + e.getMessage());
            }
            purgeOldLocked();
            ensureWriterLocked();
            installTeeLocked();
        }
        info("日志目录：" + logDir.toAbsolutePath().normalize()
                + "｜文件 " + BotLog.filePrefix + "-*.log｜保留最近 " + BotLog.retainDays + " 天");
    }

    private static String stampPrefix() {
        return LocalDateTime.now(ZONE).format(TS) + " ";
    }

    /** 控制台与落盘同一行，均带时间戳。 */
    public static void info(String message) {
        String stamped = stampPrefix() + "[大肥鱼] " + (message == null ? "" : message);
        CONSOLE.println(stamped);
        writeStampedLine(stamped);
    }

    /** 供 tee 使用：已是完整一行（可含换行已剥掉）。 */
    static void appendExternalLine(String line) {
        if (line == null) {
            return;
        }
        String t = line.stripTrailing();
        if (t.isEmpty()) {
            return;
        }
        appendFile(t);
    }

    private static void appendFile(String line) {
        writeStampedLine(stampPrefix() + line);
    }

    private static void writeStampedLine(String stampedLine) {
        synchronized (LOCK) {
            try {
                ensureWriterLocked();
                if (openFile == null) {
                    return;
                }
                Files.writeString(openFile, stampedLine + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                CONSOLE.println(stampPrefix() + "[大肥鱼] 警告：写日志失败：" + e.getMessage());
            }
        }
    }

    private static void ensureWriterLocked() {
        String day = LocalDate.now(ZONE).format(DAY);
        if (day.equals(openDay) && openFile != null) {
            return;
        }
        boolean rolled = openDay != null && !openDay.isEmpty() && !day.equals(openDay);
        openDay = day;
        openFile = logDir.resolve(filePrefix + "-" + day + ".log");
        try {
            Files.createDirectories(logDir);
        } catch (IOException ignored) {
        }
        // 跨天换文件时再清一次，长期挂着的进程也不用外部定时脚本
        if (rolled) {
            purgeOldLocked();
        }
    }

    private static void purgeOldLocked() {
        if (!Files.isDirectory(logDir)) {
            return;
        }
        LocalDate cutoff = LocalDate.now(ZONE).minusDays(retainDays - 1L);
        Pattern dayInName = Pattern.compile(Pattern.quote(filePrefix) + "-(\\d{4}-\\d{2}-\\d{2})\\.log");
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(logDir, filePrefix + "-*.log")) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                Matcher m = dayInName.matcher(name);
                LocalDate fileDay = null;
                if (m.matches()) {
                    try {
                        fileDay = LocalDate.parse(m.group(1), DAY);
                    } catch (DateTimeParseException ignored) {
                    }
                }
                boolean old = fileDay != null
                        ? fileDay.isBefore(cutoff)
                        : Files.getLastModifiedTime(file).toInstant()
                                .atZone(ZONE).toLocalDate().isBefore(cutoff);
                if (old) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void installTeeLocked() {
        if (teeInstalled) {
            return;
        }
        System.setOut(new PrintStream(new TeeStream(System.out), true, CONSOLE_CS));
        System.setErr(new PrintStream(new TeeStream(System.err), true, CONSOLE_CS));
        teeInstalled = true;
    }

    /**
     * 选择控制台字节编码。
     * <ol>
     *   <li>{@code -Dfishbot.console.encoding=…} 强制（run.ps1 会设 UTF-8）</li>
     *   <li>Cursor / VS Code / Windows Terminal → UTF-8（优先于不可靠的子进程 chcp）</li>
     *   <li>{@code -Dfile.encoding=UTF-8} 且非明确 GBK 控制台 → UTF-8</li>
     *   <li>中文 Windows 默认 CMD → GBK</li>
     * </ol>
     */
    private static Charset consoleCharset() {
        String forced = System.getProperty("fishbot.console.encoding");
        if (forced != null && !forced.isBlank()) {
            try {
                return Charset.forName(forced.trim());
            } catch (Exception ignored) {
            }
        }
        // 子进程 chcp 常误报 936，IDE 里必须先认 UTF-8 宿主
        if (likelyUtf8HostTerminal()) {
            return StandardCharsets.UTF_8;
        }
        String fe = System.getProperty("file.encoding", "");
        if (fe.equalsIgnoreCase("UTF-8") || fe.equalsIgnoreCase("UTF8")) {
            return StandardCharsets.UTF_8;
        }
        Integer cp = windowsConsoleCodePage();
        if (cp != null && cp == 65001) {
            return StandardCharsets.UTF_8;
        }
        if (cp != null && (cp == 936 || cp == 54936)) {
            try {
                return Charset.forName("GBK");
            } catch (Exception ignored) {
            }
        }
        for (String key : new String[] {"stdout.encoding", "native.encoding", "sun.stdout.encoding"}) {
            String name = System.getProperty(key);
            if (name != null && !name.isBlank()) {
                try {
                    return Charset.forName(name.trim());
                } catch (Exception ignored) {
                }
            }
        }
        return Charset.defaultCharset();
    }

    /** 仅作参考；子进程新建控制台时可能不准，不要压过 IDE 判断。 */
    private static Integer windowsConsoleCodePage() {
        String os = System.getProperty("os.name", "");
        if (!os.toLowerCase(java.util.Locale.ROOT).contains("win")) {
            return null;
        }
        try {
            Process p = new ProcessBuilder("cmd.exe", "/c", "chcp")
                    .redirectErrorStream(true)
                    .start();
            byte[] raw = p.getInputStream().readAllBytes();
            p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            String text = new String(raw, StandardCharsets.US_ASCII);
            Matcher m = CHCP_CODE.matcher(text);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Cursor / VS Code / Windows Terminal 集成终端按 UTF-8 显示。 */
    private static boolean likelyUtf8HostTerminal() {
        if (System.getenv("WT_SESSION") != null) {
            return true;
        }
        if (System.getenv("TERM_PROGRAM") != null) {
            return true;
        }
        if (System.getenv("VSCODE_PID") != null
                || System.getenv("VSCODE_INJECTION") != null
                || System.getenv("VSCODE_CWD") != null) {
            return true;
        }
        // Cursor 常见环境变量
        if (System.getenv("CURSOR_TRACE_ID") != null
                || System.getenv("CURSOR_AGENT") != null
                || System.getenv("CURSOR_SESSION_ID") != null) {
            return true;
        }
        String session = System.getenv("TERM_SESSION_ID");
        if (session != null && !session.isBlank()) {
            return true;
        }
        return false;
    }

    /** 旁路复制到日志文件；控制台仍走原 PrintStream。 */
    private static final class TeeStream extends OutputStream {
        private final PrintStream sink;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream(256);

        TeeStream(PrintStream sink) {
            this.sink = sink;
        }

        @Override
        public void write(int b) {
            sink.write(b);
            if (b == '\n') {
                flushLine();
            } else if (b != '\r') {
                buf.write(b);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) {
            sink.write(b, off, len);
            for (int i = off; i < off + len; i++) {
                byte c = b[i];
                if (c == '\n') {
                    flushLine();
                } else if (c != '\r') {
                    buf.write(c);
                }
            }
        }

        @Override
        public void flush() {
            sink.flush();
        }

        private void flushLine() {
            String line = buf.toString(StandardCharsets.UTF_8);
            buf.reset();
            // 避免把我们自己经 CONSOLE 打的行再 tee 一遍：CONSOLE 不走 System.out
            appendExternalLine(line);
        }
    }
}
