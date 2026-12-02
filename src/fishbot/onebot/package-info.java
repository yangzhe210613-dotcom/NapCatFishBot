/**
 * OneBot 11 协议适配（本项目只用正向 WebSocket）。
 *
 * <p>NapCat 把 QQ 事件推成 JSON；我们用 {@link fishbot.onebot.OneBotClient}：</p>
 * <ul>
 *   <li>{@code send} — 发群/私聊，不关心回包</li>
 *   <li>{@code call} — 带 {@code echo} 发请求，等对应回包（如 get_record、历史消息）</li>
 * </ul>
 */
package fishbot.onebot;
