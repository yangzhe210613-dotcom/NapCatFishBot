package fishbot.speech;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import fishbot.agent.AgentConfig;
import fishbot.util.BotLog;

/**
 * 家宽本机 RVC Worker：接收服务器 Bot 传来的 wav，跑 Applio，把结果传回。
 *
 * <pre>
 *   java -Dfile.encoding=UTF-8 -Dfishbot.console.encoding=UTF-8 -cp out fishbot.speech.RvcWorkerMain [config]
 * </pre>
 *
 * <p>接口：{@code POST /rvc}（body=audio/wav）→ 200 + wav；{@code GET /health} → ok。</p>
 * <p>临时文件：{@code C:\tmp\RVC Worker\tmp-rvc-worker}；日志：{@code C:\log\RVC Worker}。</p>
 */
public final class RvcWorkerMain {

    static final Path LOG_DIR = Path.of("C:\\log\\RVC Worker");
    static final Path TMP_DIR = Path.of("C:\\tmp\\RVC Worker\\tmp-rvc-worker");

    public static void main(String[] args) throws Exception {
        Path configPath = Path.of(args.length > 0 ? args[0] : "config/agent.json");
        AgentConfig config = AgentConfig.load(configPath);
        BotLog.init(LOG_DIR, 30, "rvc-worker");
        BotLog.info("临时目录：" + TMP_DIR.toAbsolutePath().normalize());

        if (!config.rvcLocalReady()) {
            BotLog.info("RVC Worker 启动失败：本机 Applio/模型未就绪，请检查 rvc.workDir/python/pth/index");
            System.exit(1);
        }

        ApplioRvcClient rvc = new ApplioRvcClient(config, (level, msg) -> {
            if ("error".equals(level)) {
                BotLog.info("错误：" + msg);
            } else if ("warn".equals(level)) {
                BotLog.info("警告：" + msg);
            } else {
                BotLog.info(msg);
            }
        });

        int port = config.rvcWorkerPort;
        String token = config.rvcRemoteToken == null ? "" : config.rvcRemoteToken.trim();
        Files.createDirectories(TMP_DIR);

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/health", ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "method not allowed");
                return;
            }
            sendText(ex, 200, "ok");
        });
        server.createContext("/rvc", ex -> handleRvc(ex, rvc, token, TMP_DIR));
        server.setExecutor(Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "rvc-worker");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        BotLog.info("RVC Worker 已监听 http://0.0.0.0:" + port + "/rvc"
                + (token.isBlank() ? "｜无 Token（建议配置 rvc.remoteToken）" : "｜Token 校验开")
                + "｜Applio " + config.rvcWorkDir);
        String locals = localIpv4Hint(port);
        if (!locals.isBlank()) {
            BotLog.info("本机候选地址（IP 会变时可全部写入服务器 remoteUrls）：" + locals);
        }
        BotLog.info("服务器 Bot：rvc.mode=remote，remoteUrls 填可达地址；连不上会回退原唱");
    }

    /** 枚举本机非回环 IPv4，方便填 remoteUrls。 */
    private static String localIpv4Hint(int port) {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nics =
                    java.net.NetworkInterface.getNetworkInterfaces();
            java.util.List<String> urls = new java.util.ArrayList<>();
            while (nics.hasMoreElements()) {
                java.net.NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        urls.add("http://" + a.getHostAddress() + ":" + port + "/rvc");
                    }
                }
            }
            return String.join(" , ", urls);
        } catch (Exception e) {
            return "";
        }
    }

    private static void handleRvc(HttpExchange ex, ApplioRvcClient rvc, String token, Path tmpDir)
            throws IOException {
        String reqId = UUID.randomUUID().toString().substring(0, 8);
        BotLog.info("[" + reqId + "] 收到 POST /rvc");
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            BotLog.info("[" + reqId + "] 拒绝：方法不是 POST");
            sendText(ex, 405, "POST only");
            return;
        }
        if (!token.isBlank() && !tokenOk(ex.getRequestHeaders(), token)) {
            BotLog.info("[" + reqId + "] 拒绝：Token 无效");
            sendText(ex, 401, "unauthorized");
            return;
        }

        Path in = tmpDir.resolve("in-" + UUID.randomUUID() + ".wav");
        Path out = null;
        try {
            BotLog.info("[" + reqId + "] 写入临时输入｜" + in.getFileName());
            try (InputStream is = ex.getRequestBody()) {
                Files.write(in, is.readAllBytes());
            }
            long inBytes = Files.isRegularFile(in) ? Files.size(in) : 0L;
            if (!Files.isRegularFile(in) || inBytes < 44) {
                BotLog.info("[" + reqId + "] 拒绝：无效 wav｜" + inBytes + "B");
                sendText(ex, 400, "invalid wav");
                return;
            }
            BotLog.info("[" + reqId + "] 输入就绪｜" + inBytes + "B，开始 Applio 转换…");
            out = rvc.convert(in);
            long outBytes = Files.size(out);
            BotLog.info("[" + reqId + "] 转换完成｜" + out.getFileName() + "｜" + outBytes + "B，开始回传…");
            byte[] audio = Files.readAllBytes(out);
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", "audio/wav");
            ex.sendResponseHeaders(200, audio.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(audio);
            }
            BotLog.info("[" + reqId + "] 回传完成｜" + audio.length + "B");
        } catch (Exception e) {
            BotLog.info("[" + reqId + "] 失败：" + e.getMessage());
            sendText(ex, 500, e.getMessage() == null ? "rvc failed" : e.getMessage());
        } finally {
            deleteQuietly(in);
            deleteQuietly(out);
            BotLog.info("[" + reqId + "] 临时文件已清理");
            ex.close();
        }
    }

    private static boolean tokenOk(Headers headers, String expected) {
        String auth = headers.getFirst("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            if (expected.equals(auth.substring(7).trim())) {
                return true;
            }
        }
        String x = headers.getFirst("X-Rvc-Token");
        return x != null && expected.equals(x.trim());
    }

    private static void sendText(HttpExchange ex, int code, String text) throws IOException {
        byte[] b = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
        ex.close();
    }

    private static void deleteQuietly(Path p) {
        if (p == null) {
            return;
        }
        try {
            Files.deleteIfExists(p);
        } catch (Exception ignored) {
        }
    }

    private RvcWorkerMain() {
    }
}
