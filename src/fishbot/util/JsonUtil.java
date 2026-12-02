package fishbot.util;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 零依赖 JSON 小工具（正则 + 手工转义），故意不引 Jackson/Gson。
 *
 * <p>只覆盖本项目用到的形态：取字符串/数字/对象片段、转义、拼 tool_calls 等。
 * 学协议时若解析怪异，先怀疑嵌套/转义边界，再考虑换成熟库。</p>
 */
public final class JsonUtil {

    private JsonUtil() {
    }

    public static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    public static String unescape(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                out.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case '"' -> out.append('"');
                case '\\' -> out.append('\\');
                case '/' -> out.append('/');
                case 'u' -> {
                    if (i + 4 < s.length()) {
                        try {
                            out.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (NumberFormatException e) {
                            out.append("\\u");
                        }
                    } else {
                        out.append("\\u");
                    }
                }
                default -> out.append(n);
            }
        }
        return out.toString();
    }

    /** 取第一个同名字符串字段（支持常见转义）；找不到返回空串。 */
    public static String getString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(json);
        return m.find() ? unescape(m.group(1)) : "";
    }

    public static long getLong(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : 0L;
    }

    public static long getLong(String json, String key, long defaultValue) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : defaultValue;
    }

    public static double getDouble(String json, String key, double defaultValue) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)")
                .matcher(json);
        return m.find() ? Double.parseDouble(m.group(1)) : defaultValue;
    }

    public static boolean getBoolean(String json, String key, boolean defaultValue) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)")
                .matcher(json);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : defaultValue;
    }

    /** 取出第一个同名对象块（花括号匹配，字符串内花括号忽略）。 */
    public static String getObject(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\{");
        Matcher m = p.matcher(json);
        if (!m.find()) {
            return "";
        }
        int start = m.end() - 1;
        return sliceBalanced(json, start, '{', '}');
    }

    /** 解析 JSON 数组里的 QQ 号等 ID，支持数字或字符串：`[2773715877, "123"]`。 */
    public static Set<Long> getIdSet(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[");
        Matcher m = p.matcher(json);
        Set<Long> ids = new LinkedHashSet<>();
        if (!m.find()) {
            return ids;
        }
        String arrayBody = sliceBalanced(json, m.end() - 1, '[', ']');
        if (arrayBody.length() < 2) {
            return ids;
        }
        Matcher item = Pattern.compile("\"(\\d+)\"|(\\d+)").matcher(arrayBody);
        while (item.find()) {
            String raw = item.group(1) != null ? item.group(1) : item.group(2);
            try {
                ids.add(Long.parseLong(raw));
            } catch (NumberFormatException ignored) {
                // skip
            }
        }
        return ids;
    }

    /** 解析 JSON 字符串数组：`["大肥鱼", "鲸鱼娘"]`。 */
    public static List<String> getStringArray(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[");
        Matcher m = p.matcher(json);
        List<String> items = new ArrayList<>();
        if (!m.find()) {
            return items;
        }
        String arrayBody = sliceBalanced(json, m.end() - 1, '[', ']');
        if (arrayBody.length() < 2) {
            return items;
        }
        Matcher item = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"").matcher(arrayBody);
        while (item.find()) {
            String value = unescape(item.group(1)).trim();
            if (!value.isEmpty()) {
                items.add(value);
            }
        }
        return items;
    }

    /** Chat Completions 的一次 function tool_call。 */
    public record ToolCall(String id, String name, String arguments) {
    }

    /** 从 choices[0].message.tool_calls 解析本地 function 调用。 */
    public static List<ToolCall> extractToolCalls(String responseBody) {
        List<ToolCall> out = new ArrayList<>();
        if (responseBody == null || responseBody.isBlank()) {
            return out;
        }
        List<String> choices = getObjectArray(responseBody, "choices");
        if (choices.isEmpty()) {
            return out;
        }
        String message = getObject(choices.get(0), "message");
        if (message.isEmpty()) {
            return out;
        }
        for (String call : getObjectArray(message, "tool_calls")) {
            String id = getString(call, "id");
            String fn = getObject(call, "function");
            String name = getString(fn.isEmpty() ? call : fn, "name");
            String args = getString(fn.isEmpty() ? call : fn, "arguments");
            // 有的实现把 arguments 直接放成对象
            if (args.isBlank() && !fn.isEmpty()) {
                String argsObj = getObject(fn, "arguments");
                if (!argsObj.isBlank()) {
                    args = argsObj;
                }
            }
            if (name.isBlank()) {
                continue;
            }
            if (id.isBlank()) {
                id = "call_" + out.size();
            }
            out.add(new ToolCall(id, name, args == null ? "{}" : args));
        }
        return out;
    }

    /**
     * 从 Chat Completions 响应里抠 assistant content。
     * 优先走 choices[0].message.content；失败再扫最后一个 "content" 字符串。
     */
    /**
     * 取助手正文。优先 {@code content}；为空时回退 {@code reasoning_content}
     *（deepseek-flash 等短调用常把 YES/NO 写进 reasoning，content 留空）。
     */
    public static String extractAssistantContent(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return "";
        }
        List<String> choices = getObjectArray(responseBody, "choices");
        if (!choices.isEmpty()) {
            String fromChoice = contentOrReasoning(getObject(choices.get(0), "message"));
            if (!fromChoice.isBlank()) {
                return fromChoice;
            }
        }
        // 退路：找 message 对象后再取 content，避免误吃其它字段
        return contentOrReasoning(getObject(responseBody, "message"));
    }

    private static String contentOrReasoning(String message) {
        if (message == null || message.isEmpty()) {
            return "";
        }
        String content = getString(message, "content");
        if (!content.isBlank()) {
            return content.trim();
        }
        String reasoning = getString(message, "reasoning_content");
        return reasoning.isBlank() ? "" : reasoning.trim();
    }

    public static List<String> getObjectArray(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[");
        Matcher m = p.matcher(json);
        List<String> items = new ArrayList<>();
        if (!m.find()) {
            return items;
        }
        String arrayBody = sliceBalanced(json, m.end() - 1, '[', ']');
        if (arrayBody.length() < 2) {
            return items;
        }
        String inner = arrayBody.substring(1, arrayBody.length() - 1).trim();
        int i = 0;
        while (i < inner.length()) {
            while (i < inner.length() && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i >= inner.length()) {
                break;
            }
            if (inner.charAt(i) == '{') {
                String obj = sliceBalanced(inner, i, '{', '}');
                items.add(obj);
                i += obj.length();
            } else {
                break;
            }
            while (i < inner.length() && (Character.isWhitespace(inner.charAt(i)) || inner.charAt(i) == ',')) {
                i++;
            }
        }
        return items;
    }

    private static String sliceBalanced(String s, int openIndex, char open, char close) {
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = openIndex; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) {
                    return s.substring(openIndex, i + 1);
                }
            }
        }
        return "";
    }
}
