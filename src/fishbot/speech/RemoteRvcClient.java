package fishbot.speech;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import fishbot.agent.AgentConfig;

/**
 * 把 wav POST 到家宽/穿透上的 {@link RvcWorkerMain}，取回换声结果。
 * 支持多个 {@code remoteUrls}（IP 会变时全写上）：先试上次成功的，再依次探测。
 * 超时、HTTP 非 2xx、空包均抛错，由上层 {@code fallbackOnFail} 回退原唱。
 */
public final class RemoteRvcClient implements RvcClient {

    private final AgentConfig config;
    private final BiConsumer<String, String> logger;
    private final HttpClient http;
    private final AtomicReference<String> lastGoodUrl = new AtomicReference<>();

    public RemoteRvcClient(AgentConfig config, BiConsumer<String, String> logger) {
        this.config = config;
        this.logger = logger != null ? logger : (l, m) -> {
        };
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public boolean ready() {
        return config.rvcReady();
    }

    @Override
    public Path convert(Path inputWav) throws Exception {
        if (!ready()) {
            throw new IllegalStateException("远程 RVC 未就绪（检查 rvc.remoteUrl / remoteUrls）");
        }
        if (inputWav == null || !Files.isRegularFile(inputWav)) {
            throw new IllegalArgumentException("输入音频不存在：" + inputWav);
        }
        byte[] body = Files.readAllBytes(inputWav);
        if (body.length < 44) {
            throw new IllegalArgumentException("输入 wav 过小");
        }

        List<String> urls = orderedUrls();
        List<String> errors = new ArrayList<>();
        Duration timeout = Duration.ofSeconds(Math.max(60, config.rvcTimeoutSeconds));

        for (String url : urls) {
            try {
                Path out = postConvert(url, inputWav, body, timeout);
                lastGoodUrl.set(url);
                return out;
            } catch (Exception e) {
                String msg = root(e);
                errors.add(shortHost(url) + ": " + msg);
                log("warn", "远程 RVC 失败｜" + shortHost(url) + "｜" + msg + "，尝试下一地址…");
            }
        }

        throw new IllegalStateException("远程 RVC 全部失败｜" + String.join("；", errors));
    }

    private Path postConvert(String url, Path inputWav, byte[] body, Duration timeout) throws Exception {
        log("info", "远程 RVC 上传｜" + inputWav.getFileName() + "｜" + body.length + "B → " + url
                + "｜timeout=" + timeout.toSeconds() + "s");

        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "audio/wav")
                .header("Accept", "audio/wav")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        applyToken(b);

        HttpResponse<byte[]> resp;
        try {
            resp = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception e) {
            throw new IllegalStateException("传输失败：" + root(e), e);
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            String err = resp.body() == null ? "" : new String(resp.body(), StandardCharsets.UTF_8);
            throw new IllegalStateException("HTTP " + resp.statusCode() + "｜" + truncate(err, 200));
        }
        byte[] out = resp.body();
        if (out == null || out.length < 44) {
            throw new IllegalStateException("返回空/无效音频");
        }

        Path dir = inputWav.getParent() != null ? inputWav.getParent() : Path.of(".");
        Path outPath = dir.resolve("rvc-" + UUID.randomUUID() + ".wav");
        Files.write(outPath, out);
        log("info", "远程 RVC 完成｜" + outPath.getFileName() + "｜" + out.length + "B｜via " + shortHost(url));
        return outPath;
    }

    /** 上次成功的地址优先，其余按配置顺序。 */
    private List<String> orderedUrls() {
        List<String> configured = config.rvcRemoteUrls;
        String prefer = lastGoodUrl.get();
        if (prefer == null || prefer.isBlank() || configured.size() <= 1) {
            return configured;
        }
        List<String> out = new ArrayList<>(configured.size());
        out.add(prefer);
        for (String u : configured) {
            if (!prefer.equals(u)) {
                out.add(u);
            }
        }
        return out;
    }

    private void applyToken(HttpRequest.Builder b) {
        if (config.rvcRemoteToken != null && !config.rvcRemoteToken.isBlank()) {
            b.header("Authorization", "Bearer " + config.rvcRemoteToken.trim());
            b.header("X-Rvc-Token", config.rvcRemoteToken.trim());
        }
    }

    private void log(String level, String msg) {
        logger.accept(level, msg);
    }

    private static String shortHost(String url) {
        try {
            URI u = URI.create(url);
            String host = u.getHost();
            int port = u.getPort();
            if (host == null) {
                return url;
            }
            return port > 0 ? host + ":" + port : host;
        } catch (Exception e) {
            return url;
        }
    }

    private static String root(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return (m == null || m.isBlank()) ? t.getClass().getSimpleName() : m;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
