package fishbot.speech;

import java.net.http.HttpRequest;

import fishbot.agent.AgentConfig;

/**
 * 豆包语音鉴权头。
 *
 * <p>常见坑：把方舟（Ark）的 {@code ark-} Key 填进 {@code speech.apiKey}——语音接口会拒。
 * {@link #diagnose} 会在启动日志里点名这个问题。</p>
 */
public final class SpeechAuth {

    private SpeechAuth() {
    }

    /** 方舟（Ark）Key，不能调豆包语音。 */
    public static boolean looksLikeArkKey(String key) {
        if (key == null) {
            return false;
        }
        return key.trim().toLowerCase().startsWith("ark-");
    }

    public static boolean ready(AgentConfig c) {
        return c != null && c.speechApiKey != null && !c.speechApiKey.isBlank()
                && !looksLikeArkKey(c.speechApiKey);
    }

    public static String diagnose(AgentConfig c) {
        if (c == null) {
            return "无 speech 配置";
        }
        if (c.speechApiKey != null && !c.speechApiKey.isBlank() && looksLikeArkKey(c.speechApiKey)) {
            return "speech.apiKey 是方舟 Ark Key（ark-…），不能调豆包语音。"
                    + "请到 https://console.volcengine.com/speech/new/setting/apikeys 填写语音 API Key";
        }
        if (!ready(c)) {
            return "未配置 speech.apiKey（豆包语音控制台 API Key / DOUBAO_API_KEY）";
        }
        return "";
    }

    /** 写入鉴权头；resourceId 可空（SeedTTS 3.0 HTTP 不需要）。 */
    public static void apply(HttpRequest.Builder b, AgentConfig c, String resourceId) {
        if (!ready(c)) {
            throw new IllegalStateException(diagnose(c));
        }
        b.header("X-Api-Key", c.speechApiKey.trim());
        if (resourceId != null && !resourceId.isBlank()) {
            b.header("X-Api-Resource-Id", resourceId.trim());
        }
    }

    public static String hintIfAuthError(String statusOrBody) {
        String s = statusOrBody == null ? "" : statusOrBody;
        if (s.contains("Invalid X-Api-Key") || s.contains("45000010")
                || s.contains("unauthorized") || s.contains("authentication_error")) {
            return "（鉴权失败：请确认 speech.apiKey 是豆包语音控制台 Key，不是方舟 ark- Key）";
        }
        return "";
    }
}
