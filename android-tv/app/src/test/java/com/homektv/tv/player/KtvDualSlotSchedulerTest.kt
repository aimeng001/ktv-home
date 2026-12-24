package com.homektv.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KtvDualSlotSchedulerTest {

    private val sampleLines = listOf(
        LyricLine(5_000L, "第一句", endMs = 9_000L),
        LyricLine(9_500L, "第二句", endMs = 13_500L),
        LyricLine(14_000L, "第三句", endMs = 18_000L),
    )

    @Test
    fun introShowsFirstTwoLinesAndFourDotCountdown() {
        val state = KtvDualSlotScheduler.compute(sampleLines, positionMs = 1_500L, isPlaying = true)
        assertEquals(0, state.topIndex)
        assertEquals(1, state.bottomIndex)
        assertFalse(state.topActive)
        assertFalse(state.bottomActive)
        assertEquals(1, state.countdownDots)
        assertFalse(state.countdownAlignRight)
    }

    @Test
    fun oddEvenSlotsHoldPreviousLineBrieflyThenPreloadNext() {
        val hold = KtvDualSlotScheduler.compute(sampleLines, positionMs = 9_700L, isPlaying = true)
        assertTrue(hold.bottomActive)
        assertFalse(hold.topActive)
        assertEquals(1, hold.bottomIndex)
        assertEquals(0, hold.topIndex)

        val preloaded = KtvDualSlotScheduler.compute(sampleLines, positionMs = 10_200L, isPlaying = true)
        assertTrue(preloaded.bottomActive)
        assertEquals(1, preloaded.bottomIndex)
        assertEquals(2, preloaded.topIndex)
    }

    @Test
    fun interludeTriggersCountdownAlignedToUpcomingSlot() {
        val lines = listOf(
            LyricLine(2_000L, "主歌尾句", endMs = 5_000L),
            LyricLine(15_000L, "副歌首句", endMs = 19_000L),
        )
        val state = KtvDualSlotScheduler.compute(lines, positionMs = 13_500L, isPlaying = true)
        assertEquals(3, state.countdownDots)
        assertTrue(state.countdownAlignRight)
    }

    @Test
    fun longIntroHidesLyricsUntilTenSecondsBeforeFirstLine() {
        val lines = listOf(
            LyricLine(20_000L, "长前奏首句", endMs = 24_000L),
            LyricLine(24_500L, "长前奏次句", endMs = 28_500L),
        )
        val hiddenStart = KtvDualSlotScheduler.compute(lines, positionMs = 0L, isPlaying = true)
        assertEquals(-1, hiddenStart.topIndex)
        assertEquals(-1, hiddenStart.bottomIndex)
        assertEquals(0, hiddenStart.countdownDots)

        val hiddenEdge = KtvDualSlotScheduler.compute(lines, positionMs = 9_999L, isPlaying = true)
        assertEquals(-1, hiddenEdge.topIndex)
        assertEquals(-1, hiddenEdge.bottomIndex)

        val leadIn = KtvDualSlotScheduler.compute(lines, positionMs = 10_000L, isPlaying = true)
        assertEquals(0, leadIn.topIndex)
        assertEquals(1, leadIn.bottomIndex)
        assertFalse(leadIn.topActive)
        assertFalse(leadIn.bottomActive)
        assertEquals(0, leadIn.countdownDots)

        val countdown = KtvDualSlotScheduler.compute(lines, positionMs = 16_500L, isPlaying = true)
        assertEquals(0, countdown.topIndex)
        assertEquals(1, countdown.bottomIndex)
        assertEquals(1, countdown.countdownDots)
        assertFalse(countdown.countdownAlignRight)
    }

    @Test
    fun longInterludeClearsAfterHoldThenPreShowsUpcomingParitySlots() {
        val lines = listOf(
            LyricLine(1_000L, "第一句", endMs = 5_000L),
            LyricLine(20_000L, "第二句", endMs = 24_000L),
            LyricLine(24_500L, "第三句", endMs = 28_000L),
        )
        val hold = KtvDualSlotScheduler.compute(lines, positionMs = 6_400L, isPlaying = true)
        assertEquals(0, hold.topIndex)
        assertTrue(hold.topActive)

        val cleared = KtvDualSlotScheduler.compute(lines, positionMs = 6_500L, isPlaying = true)
        assertEquals(-1, cleared.topIndex)
        assertEquals(-1, cleared.bottomIndex)
        assertEquals(0, cleared.countdownDots)

        val preShowOdd = KtvDualSlotScheduler.compute(lines, positionMs = 10_000L, isPlaying = true)
        assertEquals(2, preShowOdd.topIndex)
        assertEquals(1, preShowOdd.bottomIndex)
        assertFalse(preShowOdd.topActive)
        assertFalse(preShowOdd.bottomActive)

        val countdownOdd = KtvDualSlotScheduler.compute(lines, positionMs = 16_500L, isPlaying = true)
        assertEquals(1, countdownOdd.countdownDots)
        assertTrue(countdownOdd.countdownAlignRight)

        val evenNext = listOf(
            LyricLine(1_000L, "第1句", endMs = 4_000L),
            LyricLine(4_500L, "第2句", endMs = 7_500L),
            LyricLine(22_000L, "第3句", endMs = 26_000L),
            LyricLine(26_500L, "第4句", endMs = 30_000L),
        )
        val preShowEven = KtvDualSlotScheduler.compute(evenNext, positionMs = 12_000L, isPlaying = true)
        assertEquals(2, preShowEven.topIndex)
        assertEquals(3, preShowEven.bottomIndex)
        assertFalse(preShowEven.topActive)
        assertFalse(preShowEven.bottomActive)
    }
}
