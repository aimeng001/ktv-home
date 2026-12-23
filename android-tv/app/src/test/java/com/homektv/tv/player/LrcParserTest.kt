package com.homektv.tv.player

import org.junit.Assert.assertEquals
import org.junit.Test

class LrcParserTest {

    @Test
    fun parsesLineLyricsAndSortsByTime() {
        val lines = LrcParser.parse("[00:12.00]后一句\n[00:05.50]先一句")

        assertEquals(listOf(5500L, 12000L), lines.map { it.startMs })
        assertEquals(listOf("先一句", "后一句"), lines.map { it.text })
    }

    @Test
    fun parsesEnhancedWordTiming() {
        val line = LrcParser.parse("[00:10.00]<00:10.00>晴<00:10.30>天").single()

        assertEquals("晴天", line.text)
        assertEquals(listOf(10000L, 10300L), line.words.map { it.startMs })
        assertEquals(listOf("晴", "天"), line.words.map { it.text })
    }

    @Test
    fun expandsMultipleLineTimestamps() {
        val lines = LrcParser.parse("[00:01.00][00:05.00]副歌")

        assertEquals(listOf(1000L, 5000L), lines.map { it.startMs })
        assertEquals(listOf("副歌", "副歌"), lines.map { it.text })
    }

    @Test
    fun capturesTrailingEndTagAsExplicitEndMs() {
        val line = LrcParser.parse("[00:21.350]<00:21.350>一<00:21.630>封<00:21.871>信<00:22.231>").single()

        assertEquals("一封信", line.text)
        assertEquals(22231L, line.endMs)
        assertEquals(3, line.words.size)
    }

    @Test
    fun appliesStandardOffsetTagToLinesWordsAndEndMs() {
        val earlier = LrcParser.parse("[offset:+500]\n[00:00.300]开头\n[00:21.350]<00:21.350>一<00:21.630>封<00:22.000>")
        assertEquals(0L, earlier[0].startMs)
        assertEquals(20850L, earlier[1].startMs)
        assertEquals(listOf(20850L, 21130L), earlier[1].words.map { it.startMs })
        assertEquals(21500L, earlier[1].endMs)

        val later = LrcParser.parse("[offset:-300]\n[00:10.000]延后").single()
        assertEquals(10300L, later.startMs)
    }
}
