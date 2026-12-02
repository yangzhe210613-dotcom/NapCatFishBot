/**
 * 语音相关：听 → 说 → 唱 →（可选）换声。
 *
 * <ol>
 *   <li>{@link fishbot.speech.VoiceResolver} — CQ 语音变成可识别的音频字节</li>
 *   <li>{@link fishbot.speech.DoubaoAsrClient} — 豆包 ASR 转写</li>
 *   <li>{@link fishbot.speech.DoubaoTtsClient} — 豆包 TTS（含复刻音色）</li>
 *   <li>{@link fishbot.speech.DoubaoS2sClient} — S2S-O2.0 端到端（唱歌）</li>
 *   <li>{@link fishbot.speech.RvcClient} — RVC 接口；{@code local}={@link fishbot.speech.ApplioRvcClient}，{@code remote}={@link fishbot.speech.RemoteRvcClient}</li>
 *   <li>{@link fishbot.speech.RvcWorkerMain} — 家宽 HTTP Worker（收 wav → Applio → 回传）</li>
 *   <li>{@link fishbot.speech.RealtimeDialogFrames} — S2S WebSocket 二进制帧编解码</li>
 *   <li>{@link fishbot.speech.SpeechAuth} — 语音 Key 校验（拒绝 ark-）</li>
 * </ol>
 *
 * <p>唱歌链路：S2S 出 wav →（可选本机/远程 RVC；失败可回退原唱）→ NapCat {@code record}。</p>
 */
package fishbot.speech;
