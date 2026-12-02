package fishbot.speech;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 豆包 Realtime Dialogue WebSocket 二进制帧。
 *
 * <p>学习时对照官方事件号：连接/会话生命周期、{@code CHAT_TEXT_QUERY}、{@code TTS_RESPONSE} 等。
 * {@link DoubaoS2sClient} 只关心「发文本 query → 收音频帧直到结束」。</p>
 */
public final class RealtimeDialogFrames {

    public static final int EVENT_START_CONNECTION = 1;
    public static final int EVENT_FINISH_CONNECTION = 2;
    public static final int EVENT_CONNECTION_STARTED = 50;
    public static final int EVENT_START_SESSION = 100;
    public static final int EVENT_FINISH_SESSION = 102;
    public static final int EVENT_SESSION_STARTED = 150;
    public static final int EVENT_SESSION_FINISHED = 152;
    public static final int EVENT_SESSION_FAILED = 153;
    public static final int EVENT_SAY_HELLO = 300;
    public static final int EVENT_CHAT_TTS_TEXT = 500;
    public static final int EVENT_CHAT_TEXT_QUERY = 501;
    public static final int EVENT_TTS_SENTENCE_START = 350;
    public static final int EVENT_TTS_SENTENCE_END = 351;
    public static final int EVENT_TTS_RESPONSE = 352;
    public static final int EVENT_TTS_ENDED = 359;
    public static final int EVENT_CHAT_TEXT_QUERY_CONFIRMED = 553;
    public static final int EVENT_LLM_ENDED = 559;

    private static final int MSG_FULL_CLIENT = 0x10;
    private static final int MSG_FULL_SERVER = 0x90;
    private static final int MSG_AUDIO_SERVER = 0xB0;
    private static final int MSG_ERROR = 0xF0;
    private static final int FLAG_WITH_EVENT = 0x04;
    private static final int SER_JSON = 0x10;
    private static final int SER_RAW = 0x00;
    private static final int COMP_NONE = 0x00;

    private RealtimeDialogFrames() {
    }

    public static byte[] encodeJsonEvent(int event, String sessionId, String json) {
        byte[] payload = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        return encode(MSG_FULL_CLIENT, SER_JSON, event, sessionId, payload);
    }

    public static byte[] encode(int msgType, int serialization, int event, String sessionId, byte[] payload) {
        if (payload == null) {
            payload = new byte[0];
        }
        boolean skipSession = event == 1 || event == 2 || event == 50 || event == 51 || event == 52;
        byte[] sid = null;
        if (!skipSession) {
            if (sessionId == null || sessionId.isBlank()) {
                throw new IllegalArgumentException("session_id required for event=" + event);
            }
            sid = sessionId.getBytes(StandardCharsets.UTF_8);
        }
        int size = 4 + 4; // header + event
        if (sid != null) {
            size += 4 + sid.length;
        }
        size += 4 + payload.length;
        ByteBuffer buf = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) 0x11);
        buf.put((byte) (msgType | FLAG_WITH_EVENT));
        buf.put((byte) (serialization | COMP_NONE));
        buf.put((byte) 0x00);
        buf.putInt(event);
        if (sid != null) {
            buf.putInt(sid.length);
            buf.put(sid);
        }
        buf.putInt(payload.length);
        buf.put(payload);
        return buf.array();
    }

    public static Decoded decode(byte[] frame) {
        if (frame == null || frame.length < 8) {
            throw new IllegalArgumentException("frame too short");
        }
        int headerNibble = frame[0] & 0x0F;
        int offset = 4 * headerNibble;
        if (offset < 4) {
            offset = 4;
        }
        if (frame.length < offset) {
            throw new IllegalArgumentException("frame too short for header");
        }
        int typeAndFlag = frame[1] & 0xFF;
        int serAndComp = frame[2] & 0xFF;
        int msgType = typeAndFlag & 0xF0;
        int flags = typeAndFlag & 0x0F;
        boolean withEvent = (flags & FLAG_WITH_EVENT) != 0;
        boolean withSeq = (flags & 0x01) != 0 || (flags & 0x03) == 0x03;

        Integer errorCode = null;
        if (msgType == MSG_ERROR) {
            errorCode = readInt(frame, offset);
            offset += 4;
        }
        if (withSeq && (msgType == 0x20 || msgType == MSG_AUDIO_SERVER)) {
            offset += 4; // skip sequence
        }
        Integer event = null;
        String sessionId = null;
        String connectId = null;
        if (withEvent) {
            event = readInt(frame, offset);
            offset += 4;
            boolean skipSession = event == 1 || event == 2 || event == 50 || event == 51 || event == 52;
            if (!skipSession) {
                int sidLen = readUInt(frame, offset);
                offset += 4;
                if (sidLen > 0) {
                    sessionId = new String(frame, offset, sidLen, StandardCharsets.UTF_8);
                    offset += sidLen;
                } else {
                    sessionId = "";
                }
            }
            if (event == 50 || event == 51 || event == 52) {
                int cidLen = readUInt(frame, offset);
                offset += 4;
                if (cidLen > 0) {
                    connectId = new String(frame, offset, cidLen, StandardCharsets.UTF_8);
                    offset += cidLen;
                } else {
                    connectId = "";
                }
            }
        }
        int payloadLen = readUInt(frame, offset);
        offset += 4;
        if (offset + payloadLen > frame.length) {
            throw new IllegalArgumentException("frame too short for payload");
        }
        byte[] payload = Arrays.copyOfRange(frame, offset, offset + payloadLen);
        int serialization = serAndComp & 0xF0;
        String json = null;
        if (serialization == SER_JSON && payload.length > 0) {
            json = new String(payload, StandardCharsets.UTF_8);
        }
        boolean raw = serialization == SER_RAW;
        return new Decoded(
                msgType, event, sessionId, connectId, errorCode, payload, json,
                msgType == MSG_AUDIO_SERVER, raw);
    }

    private static int readInt(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).order(ByteOrder.BIG_ENDIAN).getInt();
    }

    private static int readUInt(byte[] b, int off) {
        return readInt(b, off);
    }

    public record Decoded(
            int msgType,
            Integer event,
            String sessionId,
            String connectId,
            Integer errorCode,
            byte[] payload,
            String json,
            boolean audioOnly,
            boolean rawPayload) {
        public boolean isError() {
            return msgType == MSG_ERROR || (errorCode != null && errorCode != 0);
        }

        /** 可作为 PCM/Opus 音频载荷写入的帧。 */
        public boolean isAudioPayload() {
            if (payload == null || payload.length == 0) {
                return false;
            }
            // 音频专用帧，或带 352 事件的 raw 载荷；避免 JSON 控制帧混进 PCM
            if (audioOnly && rawPayload) {
                return true;
            }
            return event != null && event == EVENT_TTS_RESPONSE && rawPayload && !audioOnly;
        }
    }

    /** PCM s16le 单声道 → WAV。 */
    public static byte[] pcmS16leToWav(byte[] pcm, int sampleRate, int channels) {
        if (pcm == null) {
            pcm = new byte[0];
        }
        int bitsPerSample = 16;
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;
        ByteBuffer buf = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + pcm.length);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) channels);
        buf.putInt(sampleRate);
        buf.putInt(byteRate);
        buf.putShort((short) blockAlign);
        buf.putShort((short) bitsPerSample);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(pcm.length);
        buf.put(pcm);
        return buf.array();
    }
}
