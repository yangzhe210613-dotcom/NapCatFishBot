package fishbot.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@code config/prompts/*.txt} 文案库：启动加载，运行中按文件修改时间热加载。
 * <p>占位符 {@code {name}} 用 {@link #fmt} 替换。缺文件时用调用方传入的 fallback。</p>
 */
public final class PromptTexts {

    private static final AtomicReference<PromptTexts> INSTANCE = new AtomicReference<>();
    private static final long CHECK_INTERVAL_MS = 2000L;

    private final Path dir;
    private volatile Map<String, String> texts = Map.of();
    private volatile long lastLoadFingerprint = Long.MIN_VALUE;
    private volatile long lastCheckMs;

    private PromptTexts(Path dir) {
        this.dir = dir;
    }

    /** 指向 {@code config/prompts}；可重复调用（测试或重载配置路径）。 */
    public static void init(Path promptsDir) {
        if (promptsDir == null) {
            return;
        }
        try {
            Files.createDirectories(promptsDir);
        } catch (IOException ignored) {
        }
        PromptTexts store = new PromptTexts(promptsDir.toAbsolutePath().normalize());
        store.reload(true);
        INSTANCE.set(store);
        BotLog.info("提示词目录：" + store.dir + "｜" + store.texts.size() + " 个文件｜改 txt 约 2 秒内热加载");
    }

    public static boolean ready() {
        return INSTANCE.get() != null;
    }

    public static Path dirOrNull() {
        PromptTexts t = INSTANCE.get();
        return t == null ? null : t.dir;
    }

    public static String get(String key, String fallback) {
        PromptTexts t = INSTANCE.get();
        if (t == null) {
            return fallback == null ? "" : fallback;
        }
        t.maybeReload();
        String v = t.texts.get(key);
        if (v == null || v.isBlank()) {
            return fallback == null ? "" : fallback;
        }
        return v;
    }

    /** {@code fmt("k", "fb", "cap", "15", "name", "稻香")} → 替换 {@code {cap}{name}} */
    public static String fmt(String key, String fallback, String... kv) {
        String s = get(key, fallback);
        if (kv == null || kv.length == 0) {
            return s;
        }
        for (int i = 0; i + 1 < kv.length; i += 2) {
            String k = kv[i];
            String v = kv[i + 1] == null ? "" : kv[i + 1];
            if (k != null && !k.isEmpty()) {
                s = s.replace("{" + k + "}", v);
            }
        }
        return s;
    }

    private void maybeReload() {
        long now = System.currentTimeMillis();
        if (now - lastCheckMs < CHECK_INTERVAL_MS) {
            return;
        }
        lastCheckMs = now;
        reload(false);
    }

    private synchronized void reload(boolean force) {
        long fp = fingerprint();
        if (!force && fp == lastLoadFingerprint) {
            return;
        }
        Map<String, String> next = new HashMap<>();
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.txt")) {
                for (Path file : stream) {
                    String name = file.getFileName().toString();
                    if (!name.endsWith(".txt")) {
                        continue;
                    }
                    String key = name.substring(0, name.length() - 4);
                    try {
                        String body = Files.readString(file, StandardCharsets.UTF_8);
                        // 统一换行；去掉文件末尾多余空行，保留段内格式
                        body = body.replace("\r\n", "\n").replace('\r', '\n').strip();
                        next.put(key, body);
                    } catch (IOException e) {
                        BotLog.info("警告：读提示词失败 " + file.getFileName() + "：" + e.getMessage());
                    }
                }
            } catch (IOException e) {
                BotLog.info("警告：扫描提示词目录失败：" + e.getMessage());
                return;
            }
        }
        texts = Map.copyOf(next);
        lastLoadFingerprint = fp;
        if (!force) {
            BotLog.info("提示词已热加载｜" + texts.size() + " 个文件 ← " + dir);
        }
    }

    /** 目录内 txt 的 mtime+size 指纹；目录不存在为 -1。 */
    private long fingerprint() {
        if (!Files.isDirectory(dir)) {
            return -1L;
        }
        long mix = 0L;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.txt")) {
            for (Path file : stream) {
                mix = mix * 31L
                        + file.getFileName().toString().hashCode()
                        + Files.getLastModifiedTime(file).toMillis()
                        + Files.size(file);
            }
        } catch (IOException e) {
            return lastLoadFingerprint;
        }
        return mix;
    }
}
