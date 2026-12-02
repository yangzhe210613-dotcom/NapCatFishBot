/**
 * QQ 消息里的媒体：解析 CQ 码，解析出图片/语音引用后再下载或转码。
 *
 * <ul>
 *   <li>{@link fishbot.media.MediaParser} — 从 raw_message 抽出 image/record/face</li>
 *   <li>{@link fishbot.media.ImageResolver} — 把引用变成 DeepSeek 可用的 URL / data URI</li>
 * </ul>
 */
package fishbot.media;
