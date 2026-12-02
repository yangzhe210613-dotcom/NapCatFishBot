/**
 * 工具类。本项目刻意不引 Jackson/Gson，用 {@link fishbot.util.JsonUtil} 手写解析以保持零依赖。
 *
 * <p>{@link fishbot.util.BotLog}：终端 + 落盘双写（默认 {@code data/logs/fishbot-*.log}；
 * RVC Worker 用 {@code C:\log\RVC Worker\rvc-worker-*.log}），行首带时间戳，默认保留 30 天。</p>
 */
package fishbot.util;
