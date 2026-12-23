package com.homektv.musicsource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.InflaterInputStream;

/**
 * 纯文本歌词格式解码与标准化工具：
 * <ul>
 *   <li>酷狗 KRC（Base64 + XOR + zlib）→ 增强逐字 LRC（{@code [mm:ss.xxx]<mm:ss.xxx>字...<end>}）</li>
 *   <li>网易云 YRC（{@code [start,dur](wStart,wDur,0)字...}）→ 增强逐字 LRC</li>
 *   <li>SRT（{@code HH:MM:SS,mmm --> HH:MM:SS,mmm}）→ 带行尾结束标签的标准 LRC</li>
 *   <li>LRC / 增强 LRC → 去 BOM、统一换行</li>
 * </ul>
 * 自动剥离开头/结尾的制作人、版权声明等非演唱行。
 */
public final class LyricFormatConverter {
    static final int MAX_LYRIC_BYTES = 512 * 1024;
    private static final int MAX_KRC_DECOMPRESSED_BYTES = 1024 * 1024;

    private static final byte[] KRC_KEY = new byte[]{
            0x40, 0x47, 0x61, 0x77, 0x5e, 0x32, 0x74, 0x47,
            0x51, 0x36, 0x31, 0x2d, (byte) 0xce, (byte) 0xd2, 0x6e, 0x69
    };

    private static final Pattern KRC_LINE = Pattern.compile("^\\[(\\d+),(\\d+)](.*)$");
    private static final Pattern KRC_WORD = Pattern.compile("<(\\d+),(\\d+),\\d+>([^<]*)");
    private static final Pattern YRC_LINE = Pattern.compile("^\\[(\\d+),(\\d+)](.*)$");
    private static final Pattern YRC_WORD = Pattern.compile("\\((\\d+),(\\d+),\\d+\\)([^()\\r\\n]*)");
    private static final Pattern SRT_TIME = Pattern.compile(
            "^(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})",
            Pattern.MULTILINE);
    private static final Pattern LRC_LINE_TAG = Pattern.compile("\\[\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?]");
    private static final Pattern LRC_WORD_TAG = Pattern.compile("<\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?>");
    private static final Pattern LRC_LINE_TAG_CAPTURE = Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern LRC_WORD_TAG_CAPTURE = Pattern.compile("<(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?>");
    private static final Pattern LRC_OFFSET_TAG = Pattern.compile("^\\s*\\[offset\\s*:\\s*([+-]?\\d+)\\s*]\\s*$", Pattern.CASE_INSENSITIVE);

    private static final Pattern CREDIT_PREFIX = Pattern.compile(
            "^(词|作词|曲|作曲|编曲|制作人|制作|吉他|贝斯|鼓|键盘|钢琴|笛|箫|二胡|古筝|琵琶|大提琴|小提琴|弦乐|配唱|和声|合声|录音|人声|混音|母带|统筹|监制|策划|宣传|出品|营销|发行|文案|设计|封面|鸣谢|特别鸣谢|感谢|总监|音乐总监|音乐制作|工作室|OP|SP|未经许可|版权|企划|推广|项目|艺术指导|演唱|原唱|翻唱|曲绘|视频|混音师|录音师|母带师|录音室|混音室|音频编辑|人声编辑|弦乐监制|弦乐编写|弦乐录音|弦乐团|乐团|管弦乐|程序员|编程|Program|Mix|Master|Vocal|Guitar|Bass|Drum|Strings|Producer|Arranged|Lyrics|Composed)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CREDIT_CONTENT = Pattern.compile(
            "(未经许可|不得翻唱|版权所有|@華文|@U\\.M\\.C|2496\\s*top\\s*music|99Studio)",
            Pattern.CASE_INSENSITIVE
    );

    private LyricFormatConverter() {}

    /** 解码酷狗 Base64 KRC 并转换为增强逐字 LRC。 */
    public static String decodeKrcBase64ToEnhancedLrc(String base64Content, String title, String artist) {
        if (base64Content == null || base64Content.isBlank()) {
            return "";
        }
        byte[] raw = Base64.getMimeDecoder().decode(base64Content.trim());
        int offset = (raw.length >= 4 && raw[0] == 'k' && raw[1] == 'r' && raw[2] == 'c' && raw[3] == '1') ? 4 : 0;
        byte[] xored = new byte[raw.length - offset];
        for (int i = 0; i < xored.length; i++) {
            xored[i] = (byte) (raw[offset + i] ^ KRC_KEY[i & 15]);
        }
        String krcText = inflateBounded(xored, MAX_KRC_DECOMPRESSED_BYTES);
        return convertKrcTextToEnhancedLrc(krcText, title, artist);
    }

    /** 将已解压的 KRC 文本转换为增强逐字 LRC（附带行尾结束锚点）。 */
    public static String convertKrcTextToEnhancedLrc(String krcText, String title, String artist) {
        if (krcText == null || krcText.isBlank()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        appendMetaHeaders(lines, title, artist, "HomeKTV-KRC");
        boolean started = false;
        int sungCount = 0;
        for (String rawLine : krcText.split("\\r?\\n")) {
            Matcher lm = KRC_LINE.matcher(rawLine.trim());
            if (!lm.matches()) {
                continue;
            }
            long startMs = parseLongSafe(lm.group(1));
            long durMs = parseLongSafe(lm.group(2));
            String body = lm.group(3);
            String plain = body.replaceAll("<\\d+,\\d+,\\d+>", "").trim();
            if (isSkippedLine(plain, started, title, artist)) {
                continue;
            }
            started = true;
            StringBuilder row = new StringBuilder();
            row.append('[').append(formatLrcTime(startMs)).append(']');
            long lastEnd = startMs;
            int wordCount = 0;
            Matcher wm = KRC_WORD.matcher(body);
            while (wm.find()) {
                String text = wm.group(3);
                if (text == null || text.isEmpty()) {
                    continue;
                }
                long wStart = startMs + parseLongSafe(wm.group(1));
                long wDur = Math.max(0L, parseLongSafe(wm.group(2)));
                lastEnd = Math.max(lastEnd, wStart + wDur);
                row.append('<').append(formatLrcTime(wStart)).append('>').append(text);
                wordCount++;
            }
            if (wordCount == 0) {
                continue;
            }
            long lineEnd = Math.max(lastEnd, startMs + Math.max(0L, durMs));
            row.append('<').append(formatLrcTime(lineEnd)).append('>');
            lines.add(row.toString());
            sungCount++;
        }
        return sungCount == 0 ? "" : String.join("\n", lines) + "\n";
    }

    /** 将网易云 YRC 文本转换为增强逐字 LRC。 */
    public static String convertYrcToEnhancedLrc(String yrcText, String title, String artist) {
        if (yrcText == null || yrcText.isBlank()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        appendMetaHeaders(lines, title, artist, "HomeKTV-YRC");
        boolean started = false;
        int sungCount = 0;
        for (String rawLine : yrcText.split("\\r?\\n")) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("{")) {
                continue;
            }
            Matcher lm = YRC_LINE.matcher(trimmed);
            if (!lm.matches()) {
                continue;
            }
            long startMs = parseLongSafe(lm.group(1));
            long durMs = parseLongSafe(lm.group(2));
            String body = lm.group(3);
            String plain = body.replaceAll("\\(\\d+,\\d+,\\d+\\)", "").trim();
            if (isSkippedLine(plain, started, title, artist)) {
                continue;
            }
            started = true;
            StringBuilder row = new StringBuilder();
            row.append('[').append(formatLrcTime(startMs)).append(']');
            long lastEnd = startMs;
            int wordCount = 0;
            Matcher wm = YRC_WORD.matcher(body);
            while (wm.find()) {
                String text = wm.group(3);
                if (text == null || text.isEmpty()) {
                    continue;
                }
                long wStart = parseLongSafe(wm.group(1));
                long wDur = Math.max(0L, parseLongSafe(wm.group(2)));
                lastEnd = Math.max(lastEnd, wStart + wDur);
                row.append('<').append(formatLrcTime(wStart)).append('>').append(text);
                wordCount++;
            }
            if (wordCount == 0) {
                continue;
            }
            long lineEnd = Math.max(lastEnd, startMs + Math.max(0L, durMs));
            row.append('<').append(formatLrcTime(lineEnd)).append('>');
            lines.add(row.toString());
            sungCount++;
        }
        return sungCount == 0 ? "" : String.join("\n", lines) + "\n";
    }

    /** 将 SRT 字幕文本转换为带行尾结束标签的 LRC（保留原始句级时间轴）。 */
    public static String convertSrtToLrc(String srtText, String title, String artist) {
        if (srtText == null || srtText.isBlank()) {
            return "";
        }
        String clean = stripBom(srtText).replace("\r\n", "\n").replace('\r', '\n');
        List<TimedLine> parsed = new ArrayList<>();
        String[] blocks = clean.split("\\n{2,}");
        for (String block : blocks) {
            String[] rows = block.strip().split("\\n");
            int timeIdx = -1;
            Matcher tm = null;
            for (int i = 0; i < Math.min(rows.length, 3); i++) {
                Matcher candidate = SRT_TIME.matcher(rows[i].trim());
                if (candidate.find()) {
                    timeIdx = i;
                    tm = candidate;
                    break;
                }
            }
            if (timeIdx < 0 || tm == null) {
                continue;
            }
            long startMs = toMillis(tm.group(1), tm.group(2), tm.group(3), tm.group(4));
            long endMs = toMillis(tm.group(5), tm.group(6), tm.group(7), tm.group(8));
            StringBuilder textBuilder = new StringBuilder();
            for (int i = timeIdx + 1; i < rows.length; i++) {
                String line = rows[i].replaceAll("<[^>]+>", "").trim();
                if (line.isEmpty()) {
                    continue;
                }
                if (!textBuilder.isEmpty()) {
                    textBuilder.append(' ');
                }
                textBuilder.append(line);
            }
            String text = textBuilder.toString().trim();
            if (!text.isEmpty()) {
                parsed.add(new TimedLine(startMs, Math.max(startMs, endMs), text));
            }
        }
        parsed.sort(Comparator.comparingLong(TimedLine::startMs));
        List<String> out = new ArrayList<>();
        appendMetaHeaders(out, title, artist, "HomeKTV-SRT");
        boolean started = false;
        int sungCount = 0;
        for (TimedLine line : parsed) {
            if (isSkippedLine(line.text(), started, title, artist)) {
                continue;
            }
            started = true;
            String endTag = line.endMs() > line.startMs() ? "<" + formatLrcTime(line.endMs()) + ">" : "";
            out.add("[" + formatLrcTime(line.startMs()) + "]" + line.text() + endTag);
            sungCount++;
        }
        return sungCount == 0 ? "" : String.join("\n", out) + "\n";
    }

    /** 自动识别输入格式（SRT / KRC 明文 / YRC / LRC / 增强 LRC）并标准化为 UTF-8 LRC。 */
    public static String normalizeToLrc(String raw, String title, String artist) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = stripBom(raw).replace("\r\n", "\n").replace('\r', '\n').trim();
        if (SRT_TIME.matcher(text).find()) {
            return convertSrtToLrc(text, title, artist);
        }
        if (text.contains("<") && KRC_LINE.matcher(firstTimedLine(text)).matches() && Pattern.compile("<\\d+,\\d+,\\d+>").matcher(text).find()) {
            return convertKrcTextToEnhancedLrc(text, title, artist);
        }
        if (YRC_LINE.matcher(firstTimedLine(text)).matches() && Pattern.compile("\\(\\d+,\\d+,\\d+\\)").matcher(text).find()) {
            return convertYrcToEnhancedLrc(text, title, artist);
        }
        return text + "\n";
    }

    public static boolean hasWordTimings(String lrcText) {
        return lrcText != null && LRC_WORD_TAG.matcher(lrcText).find();
    }

    /** 提取标准 LRC 的 [offset:±ms] 标签值（毫秒）；未设置时返回 0。 */
    public static long extractOffsetMs(String lrcText) {
        if (lrcText == null || lrcText.isBlank()) {
            return 0L;
        }
        long offset = 0L;
        for (String line : stripBom(lrcText).split("\\r?\\n")) {
            Matcher m = LRC_OFFSET_TAG.matcher(line);
            if (m.matches()) {
                offset = parseLongSafe(m.group(1));
            }
        }
        return offset;
    }

    /**
     * 将 LRC 中全部行级 {@code [mm:ss.xxx]} 与逐字 {@code <mm:ss.xxx>} 时间戳平移 {@code deltaMs} 毫秒。
     * <p>若原文包含标准 {@code [offset:X]} 标签（正数表示歌词提前 X ms），会一并折算进实际时间戳并移除旧
     * {@code [offset:...]} 头，确保旧版客户端与外部播放器均呈现一致时间轴。</p>
     */
    public static String shiftTimestamps(String lrcText, long deltaMs) {
        if (lrcText == null || lrcText.isBlank()) {
            return "";
        }
        String clean = stripBom(lrcText).replace("\r\n", "\n").replace('\r', '\n');
        long existingOffset = extractOffsetMs(clean);
        long totalShiftMs = deltaMs - existingOffset;
        if (totalShiftMs == 0L && existingOffset == 0L) {
            return clean.endsWith("\n") ? clean : clean + "\n";
        }
        StringBuilder out = new StringBuilder(clean.length() + 32);
        String[] rows = clean.split("\n", -1);
        for (int i = 0; i < rows.length; i++) {
            String row = rows[i];
            if (LRC_OFFSET_TAG.matcher(row).matches()) {
                continue;
            }
            if (i == rows.length - 1 && row.isEmpty()) {
                continue;
            }
            String shifted = replaceTags(row, LRC_LINE_TAG_CAPTURE, '[', ']', totalShiftMs);
            shifted = replaceTags(shifted, LRC_WORD_TAG_CAPTURE, '<', '>', totalShiftMs);
            out.append(shifted).append('\n');
        }
        return out.toString();
    }

    private static String replaceTags(String line, Pattern pattern, char open, char close, long deltaMs) {
        Matcher m = pattern.matcher(line);
        if (!m.find()) {
            return line;
        }
        StringBuffer sb = new StringBuffer(line.length() + 16);
        do {
            long origMs = parseLrcTagMillis(m.group(1), m.group(2), m.group(3));
            long nextMs = Math.max(0L, origMs + deltaMs);
            m.appendReplacement(sb, open + formatLrcTime(nextMs) + close);
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    private static long parseLrcTagMillis(String minStr, String secStr, String fracStr) {
        long min = parseLongSafe(minStr);
        long sec = parseLongSafe(secStr);
        long frac = 0L;
        if (fracStr != null && !fracStr.isEmpty()) {
            String padded = (fracStr + "000").substring(0, 3);
            frac = parseLongSafe(padded);
        }
        return (min * 60L + sec) * 1_000L + frac;
    }

    public static int countTimedLines(String lrcText) {
        if (lrcText == null || lrcText.isBlank()) {
            return 0;
        }
        int count = 0;
        for (String line : lrcText.split("\\r?\\n")) {
            if (LRC_LINE_TAG.matcher(line).find()) {
                count++;
            }
        }
        return count;
    }

    public static String previewText(String lrcText, int maxLines) {
        if (lrcText == null || lrcText.isBlank()) {
            return "";
        }
        List<String> preview = new ArrayList<>();
        for (String line : lrcText.split("\\r?\\n")) {
            if (!LRC_LINE_TAG.matcher(line).find()) {
                continue;
            }
            String plain = LRC_WORD_TAG.matcher(LRC_LINE_TAG.matcher(line).replaceAll("")).replaceAll("").trim();
            if (plain.isEmpty()) {
                continue;
            }
            preview.add(plain);
            if (preview.size() >= Math.max(1, maxLines)) {
                break;
            }
        }
        return String.join(" / ", preview);
    }

    public static boolean isCreditLine(String plain) {
        if (plain == null || plain.isBlank()) {
            return true;
        }
        String p = plain.trim();
        if (CREDIT_CONTENT.matcher(p).find()) {
            return true;
        }
        if (CREDIT_PREFIX.matcher(p).find()
                && (p.contains("：") || p.contains(":") || p.contains("未经") || p.contains("版权")
                || p.contains("出品") || p.contains("发行") || p.contains("制作"))) {
            return true;
        }
        return false;
    }

    public static String formatLrcTime(long ms) {
        long safe = Math.max(0L, ms);
        long minutes = safe / 60_000L;
        long rem = safe % 60_000L;
        long seconds = rem / 1_000L;
        long millis = rem % 1_000L;
        return String.format("%02d:%02d.%03d", minutes, seconds, millis);
    }

    private static boolean isSkippedLine(String plain, boolean started, String title, String artist) {
        if (plain == null || plain.isBlank()) {
            return true;
        }
        if (isCreditLine(plain)) {
            return true;
        }
        if (!started && plain.contains(" - ")) {
            String compact = plain.replace(" ", "");
            boolean hasTitle = title != null && !title.isBlank() && compact.contains(title.replace(" ", ""));
            boolean hasArtist = artist != null && !artist.isBlank() && compact.contains(artist.replace(" ", ""));
            if (hasTitle && hasArtist) {
                return true;
            }
        }
        return false;
    }

    private static void appendMetaHeaders(List<String> lines, String title, String artist, String by) {
        if (title != null && !title.isBlank()) {
            lines.add("[ti:" + title.trim() + "]");
        }
        if (artist != null && !artist.isBlank()) {
            lines.add("[ar:" + artist.trim() + "]");
        }
        if (by != null && !by.isBlank()) {
            lines.add("[by:" + by.trim() + "]");
        }
    }

    private static String firstTimedLine(String text) {
        for (String line : text.split("\\n")) {
            String t = line.trim();
            if (t.startsWith("[")) {
                return t;
            }
        }
        return "";
    }

    private static String stripBom(String s) {
        return (!s.isEmpty() && s.charAt(0) == '\uFEFF') ? s.substring(1) : s;
    }

    private static long parseLongSafe(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static long toMillis(String h, String m, String s, String frac) {
        String padded = (frac + "000").substring(0, 3);
        return Long.parseLong(h) * 3_600_000L
                + Long.parseLong(m) * 60_000L
                + Long.parseLong(s) * 1_000L
                + Long.parseLong(padded);
    }

    private static String inflateBounded(byte[] data, int maxBytes) {
        try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(data));
             ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 16384))) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > maxBytes - total) {
                    throw new IllegalArgumentException("KRC 解压后体积超出安全上限");
                }
                out.write(buf, 0, n);
                total += n;
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalArgumentException("KRC 数据解压失败", ex);
        }
    }

    private record TimedLine(long startMs, long endMs, String text) {}
}
