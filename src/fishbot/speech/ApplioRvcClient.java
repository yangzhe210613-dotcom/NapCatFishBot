package fishbot.speech;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

import fishbot.agent.AgentConfig;

/**
 * 本机 Applio CLI 换声（RVC）：{@code python core.py infer ...}。
 *
 * <p>挂在 {@link fishbot.agent.AgentTools} 的 {@code sing} 之后：
 * S2S 先出 wav → 本类转音色 → 再 {@code file://} 发给 QQ。</p>
 *
 * <p>{@link ReentrantLock} 保证同机串行，避免两路推理抢满 GPU。</p>
 */
public final class ApplioRvcClient implements RvcClient {

    private final AgentConfig config;
    private final BiConsumer<String, String> logger;
    private final ReentrantLock lock = new ReentrantLock();

    public ApplioRvcClient(AgentConfig config, BiConsumer<String, String> logger) {
        this.config = config;
        this.logger = logger != null ? logger : (l, m) -> {
        };
    }

    @Override
    public boolean ready() {
        return config.rvcLocalReady();
    }

    /**
     * 将输入 wav 转为模型音色；成功返回输出路径（同目录 {@code rvc-*.wav}）。
     */
    @Override
    public Path convert(Path inputWav) throws Exception {
        if (!ready()) {
            throw new IllegalStateException("RVC 未就绪");
        }
        if (inputWav == null || !Files.isRegularFile(inputWav)) {
            throw new IllegalArgumentException("输入音频不存在：" + inputWav);
        }
        Path out = inputWav.getParent() != null
                ? inputWav.getParent().resolve("rvc-" + UUID.randomUUID() + ".wav")
                : Path.of("rvc-" + UUID.randomUUID() + ".wav");

        List<String> cmd = new ArrayList<>();
        cmd.add(config.rvcPythonPath.toAbsolutePath().toString());
        cmd.add("core.py");
        cmd.add("infer");
        cmd.add("--input-path");
        cmd.add(inputWav.toAbsolutePath().toString());
        cmd.add("--output-path");
        cmd.add(out.toAbsolutePath().toString());
        cmd.add("--pth-path");
        cmd.add(config.rvcPthPath.toAbsolutePath().toString());
        cmd.add("--index-path");
        cmd.add(config.rvcIndexPath.toAbsolutePath().toString());
        cmd.add("--f0-method");
        cmd.add(config.rvcF0Method);
        cmd.add("--index-rate");
        cmd.add(Double.toString(config.rvcIndexRate));
        cmd.add("--pitch");
        cmd.add(Integer.toString(config.rvcPitch));
        cmd.add("--export-format");
        cmd.add("WAV");
        cmd.add("--embedder-model");
        cmd.add("contentvec");

        log("info", "RVC 开始｜" + inputWav.getFileName() + " → " + out.getFileName()
                + "｜timeout=" + config.rvcTimeoutSeconds + "s");

        lock.lock();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(config.rvcWorkDir.toAbsolutePath().toFile());
            pb.redirectErrorStream(true);
            pb.environment().put("HF_ENDPOINT", "https://hf-mirror.com");
            Process proc = pb.start();

            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (output.length() < 4000) {
                        output.append(line).append('\n');
                    }
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()
                            && (trimmed.contains("infer") || trimmed.contains("success")
                            || trimmed.contains("Error") || trimmed.contains("error"))) {
                        log("info", "RVC｜" + truncate(trimmed, 160));
                    }
                }
            }

            boolean finished = proc.waitFor(config.rvcTimeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                throw new IllegalStateException("RVC 超时（>" + config.rvcTimeoutSeconds + "s）");
            }
            int code = proc.exitValue();
            if (code != 0) {
                throw new IllegalStateException("RVC 退出码 " + code + "｜"
                        + truncate(output.toString().trim(), 300));
            }

            // Applio 有时把扩展名按 export_format 改写；再兜底扫同 stem
            Path actual = resolveOutput(out);
            if (actual == null || !Files.isRegularFile(actual) || Files.size(actual) < 44) {
                throw new IllegalStateException("RVC 未生成有效输出｜"
                        + truncate(output.toString().trim(), 300));
            }
            log("info", "RVC 完成｜" + actual.getFileName() + "｜" + Files.size(actual) + "B");
            return actual;
        } finally {
            lock.unlock();
        }
    }

    private static Path resolveOutput(Path expected) throws Exception {
        if (Files.isRegularFile(expected) && Files.size(expected) >= 44) {
            return expected;
        }
        String name = expected.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        Path parent = expected.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return null;
        }
        Path[] candidates = {
                parent.resolve(stem + ".wav"),
                parent.resolve(stem + ".WAV"),
                parent.resolve(stem + ".mp3"),
        };
        for (Path c : candidates) {
            if (Files.isRegularFile(c) && Files.size(c) >= 44) {
                return c;
            }
        }
        return null;
    }

    private void log(String level, String msg) {
        logger.accept(level, msg);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
