package com.homektv.musicsource;

import com.homektv.library.LyricType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LyricFormatConverterTest {

    private static final byte[] KRC_KEY = new byte[]{
            0x40, 0x47, 0x61, 0x77, 0x5e, 0x32, 0x74, 0x47,
            0x51, 0x36, 0x31, 0x2d, (byte) 0xce, (byte) 0xd2, 0x6e, 0x69
    };

    @Test
    void decodesKrcBase64ToEnhancedWordLevelLrcAndStripsCredits() {
        String krc = String.join("\n",
                "[0,1000]<0,500,0>一生一念<500,500,0> - 段奥娟",
                "[1000,1000]<0,500,0>词：<500,500,0>雷子",
                "[21350,3936]<0,280,0>一<280,241,0>封<521,360,0>信<881,0,0> <881,256,0>一"
        );
        byte[] compressed = deflate(krc.getBytes(StandardCharsets.UTF_8));
        byte[] payload = new byte[4 + compressed.length];
        payload[0] = 'k'; payload[1] = 'r'; payload[2] = 'c'; payload[3] = '1';
        for (int i = 0; i < compressed.length; i++) {
            payload[4 + i] = (byte) (compressed[i] ^ KRC_KEY[i & 15]);
        }
        String b64 = Base64.getEncoder().encodeToString(payload);

        String enhanced = LyricFormatConverter.decodeKrcBase64ToEnhancedLrc(b64, "一生一念", "段奥娟");
        assertEquals(LyricType.WORD, LyricType.detect(enhanced));
        assertFalse(enhanced.contains("词：雷子"));
        assertFalse(enhanced.contains("一生一念 - 段奥娟"));
        assertTrue(enhanced.contains("[00:21.350]<00:21.350>一<00:21.630>封<00:21.871>信<00:22.231> <00:22.231>一<00:25.286>"));
    }

    @Test
    void convertsYrcToEnhancedWordLevelLrc() {
        String yrc = """
                {"t":0,"c":[{"tx":"作词: 某人"}]}
                [30935,2696](30935,368,0)混(31303,456,0)沌(31759,353,0)时(32112,415,0)空(32527,1104,0)中
                """;
        String enhanced = LyricFormatConverter.convertYrcToEnhancedLrc(yrc, "炽光", "希林娜依高");
        assertEquals(LyricType.WORD, LyricType.detect(enhanced));
        assertTrue(enhanced.contains("[00:30.935]<00:30.935>混<00:31.303>沌<00:31.759>时<00:32.112>空<00:32.527>中<00:33.631>"));
    }

    @Test
    void convertsSrtToLrcWithEndTagsAndStripsCredits() {
        String srt = """
                1
                00:00:01,000 --> 00:00:05,000
                作词:王梓钰 作曲:王梓钰

                2
                00:00:31,671 --> 00:00:36,238
                告诉我 风中为何 多挽歌
                """;
        String lrc = LyricFormatConverter.normalizeToLrc(srt, "淡雪浓墨", "蒋敦豪");
        assertEquals(LyricType.LINE, LyricType.detect(lrc));
        assertFalse(lrc.contains("作词:王梓钰"));
        assertTrue(lrc.contains("[00:31.671]告诉我 风中为何 多挽歌<00:36.238>"));
    }

    @Test
    void shiftsLineAndWordTimestampsAndFoldsExistingOffsetHeader() {
        String raw = String.join("\n",
                "[ti:一生一念]",
                "[offset:+200]",
                "[00:00.500]<00:00.500>前<00:00.800>奏<00:01.000>",
                "[00:21.350]<00:21.350>一<00:21.630>封<00:21.871>信<00:22.231>"
        );
        // Existing [offset:+200] means effective time is raw - 200ms; shifting by -400ms more => total -600ms
        String shifted = LyricFormatConverter.shiftTimestamps(raw, -400);
        assertFalse(shifted.contains("[offset:"));
        assertTrue(shifted.contains("[00:00.000]<00:00.000>前<00:00.200>奏<00:00.400>"));
        assertTrue(shifted.contains("[00:20.750]<00:20.750>一<00:21.030>封<00:21.271>信<00:21.631>"));
        assertEquals(200L, LyricFormatConverter.extractOffsetMs(raw));
        assertEquals(0L, LyricFormatConverter.extractOffsetMs(shifted));
    }

    private static byte[] deflate(byte[] input) {
        Deflater deflater = new Deflater();
        deflater.setInput(input);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        while (!deflater.finished()) {
            int count = deflater.deflate(buf);
            out.write(buf, 0, count);
        }
        deflater.end();
        return out.toByteArray();
    }
}
