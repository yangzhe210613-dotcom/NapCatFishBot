package fishbot.media;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 扫 {@code raw_message} 里的 CQ 码，抽出图片/语音引用与表情计数。
 *
 * <p>返回的 ref 还不是可给模型的 URL，需要再走 {@link ImageResolver} /
 * {@link fishbot.speech.VoiceResolver}。</p>
 */
public final class MediaParser {

    public record Parsed(
            String textHint,
            List<String> imageRefs,
            List<String> recordRefs,
            int faceCount,
            int stickerCount) {
        public boolean hasVision() {
            return imageRefs != null && !imageRefs.isEmpty();
        }

        public boolean hasVoice() {
            return recordRefs != null && !recordRefs.isEmpty();
        }

        public boolean hasAnyMedia() {
            return hasVision() || hasVoice() || faceCount > 0 || stickerCount > 0;
        }
    }

    private static final Pattern CQ = Pattern.compile("\\[CQ:([^,\\]]+)((?:,[^\\]]*)?)\\]");
    private static final Pattern KV = Pattern.compile(",([a-zA-Z0-9_]+)=([^\\],]*)");

    private MediaParser() {
    }

    public static Parsed parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return new Parsed("", List.of(), List.of(), 0, 0);
        }
        List<String> images = new ArrayList<>();
        List<String> records = new ArrayList<>();
        int faces = 0;
        int stickers = 0;
        StringBuilder hint = new StringBuilder();
        Matcher m = CQ.matcher(raw);
        int last = 0;
        while (m.find()) {
            if (m.start() > last) {
                hint.append(raw, last, m.start());
            }
            String type = m.group(1).toLowerCase(Locale.ROOT);
            String attrs = m.group(2) == null ? "" : m.group(2);
            switch (type) {
                case "image" -> {
                    String url = attr(attrs, "url");
                    String file = attr(attrs, "file");
                    if (!url.isBlank()) {
                        images.add(url);
                        hint.append("[图片]");
                    } else if (!file.isBlank()) {
                        images.add("file:" + file);
                        hint.append("[图片]");
                    } else {
                        hint.append("[图片]");
                    }
                }
                case "mface", "image_emoji", "sticker" -> {
                    stickers++;
                    String url = attr(attrs, "url");
                    String summary = attr(attrs, "summary");
                    if (!url.isBlank()) {
                        images.add(url);
                    }
                    if (!summary.isBlank()) {
                        hint.append("[表情包:").append(summary).append(']');
                    } else {
                        hint.append("[表情包]");
                    }
                }
                case "face" -> {
                    faces++;
                    String id = attr(attrs, "id");
                    hint.append(id.isBlank() ? "[表情]" : "[表情:" + id + "]");
                }
                case "at" -> {
                    // 留给上层剥 at；这里保留空白
                    hint.append(' ');
                }
                case "record" -> {
                    // 优先本地 path（NapCat 常带），再 url，再 file id
                    String path = attr(attrs, "path");
                    String url = attr(attrs, "url");
                    String file = attr(attrs, "file");
                    if (!path.isBlank()) {
                        records.add("path:" + path);
                    }
                    if (!url.isBlank()) {
                        records.add(url);
                    }
                    if (!file.isBlank()) {
                        records.add("file:" + file);
                    }
                    hint.append("[语音]");
                }
                case "video", "file" -> hint.append('[').append(type).append(']');
                default -> hint.append(m.group(0));
            }
            last = m.end();
        }
        if (last < raw.length()) {
            hint.append(raw.substring(last));
        }
        String text = hint.toString().replaceAll("\\s+", " ").trim();
        // 去重保序
        List<String> uniqImg = new ArrayList<>();
        for (String img : images) {
            if (!uniqImg.contains(img)) {
                uniqImg.add(img);
            }
        }
        List<String> uniqRec = new ArrayList<>();
        for (String rec : records) {
            if (!uniqRec.contains(rec)) {
                uniqRec.add(rec);
            }
        }
        return new Parsed(text, List.copyOf(uniqImg), List.copyOf(uniqRec), faces, stickers);
    }

    private static String attr(String attrs, String key) {
        Matcher m = KV.matcher(attrs);
        while (m.find()) {
            if (key.equalsIgnoreCase(m.group(1))) {
                return decodeCqValue(m.group(2));
            }
        }
        return "";
    }

    private static String decodeCqValue(String v) {
        if (v == null) {
            return "";
        }
        return v.replace("&#44;", ",")
                .replace("&#91;", "[")
                .replace("&#93;", "]")
                .replace("&amp;", "&")
                .trim();
    }
}
