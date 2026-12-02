package fishbot.speech;

import java.nio.file.Path;
import java.util.function.BiConsumer;

import fishbot.agent.AgentConfig;

/**
 * RVC 换声客户端：本机 Applio 或远程 Worker（HTTP）。
 */
public interface RvcClient {

    boolean ready();

    /** 输入 wav → 输出换声后的 wav 路径（通常同目录 {@code rvc-*.wav}）。 */
    Path convert(Path inputWav) throws Exception;

    static RvcClient create(AgentConfig config, BiConsumer<String, String> logger) {
        if (config == null || !config.rvcEnabled) {
            return null;
        }
        if (config.rvcRemote()) {
            return config.rvcReady() ? new RemoteRvcClient(config, logger) : null;
        }
        return config.rvcReady() ? new ApplioRvcClient(config, logger) : null;
    }
}
