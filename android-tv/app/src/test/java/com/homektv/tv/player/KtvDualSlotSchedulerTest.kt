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
}
