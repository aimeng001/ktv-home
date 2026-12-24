package com.homektv.tv.player

/**
 * 经典 KTV 包厢奇偶固定双槽位调度与 4 点节奏倒计时计算器（与 H5 KaraokeLyricSurface 1:1 对齐）。
 *
 * - 上行（偶数索引 0,2,4…）左对齐
 * - 下行（奇数索引 1,3,5…）右对齐
 * - 正在唱的行绝不跳换槽位；切句后上一句保留约 500ms（或句长 40%）再预加载再下一句
 */
object KtvDualSlotScheduler {
    private const val PRELOAD_HOLD_MS = 500L
    private const val DEFAULT_LINE_DURATION_MS = 4500L
    private const val INTRO_LEAD_IN_MS = 10_000L
    private const val INTERLUDE_HIDE_MIN_GAP_MS = 12_000L
    private const val INTERLUDE_HOLD_AFTER_END_MS = 1_500L
    private const val COUNTDOWN_LEAD_IN_MS = 4_000L
    private const val INTERLUDE_COUNTDOWN_MIN_GAP_MS = 8_000L

    data class SlotState(
        val topIndex: Int,
        val bottomIndex: Int,
        val topActive: Boolean,
        val bottomActive: Boolean,
        val countdownDots: Int,
        val countdownAlignRight: Boolean,
    )

    fun compute(lines: List<LyricLine>, positionMs: Long, isPlaying: Boolean): SlotState {
        if (lines.isEmpty()) {
            return SlotState(-1, -1, topActive = false, bottomActive = false, countdownDots = 0, countdownAlignRight = false)
        }
        val activeIndex = findActiveIndex(lines, positionMs)
        val topIndex: Int
        val bottomIndex: Int
        val topActive: Boolean
        val bottomActive: Boolean
        if (activeIndex < 0) {
            val firstStart = lines.first().startMs
            if (positionMs >= firstStart - INTRO_LEAD_IN_MS) {
                topIndex = 0
                bottomIndex = if (lines.size > 1) 1 else -1
            } else {
                topIndex = -1
                bottomIndex = -1
            }
            topActive = false
            bottomActive = false
        } else {
            val interludeSlot = resolveInterludeSlot(lines, activeIndex, positionMs)
            if (interludeSlot != null) {
                topIndex = interludeSlot.first
                bottomIndex = interludeSlot.second
                topActive = false
                bottomActive = false
            } else {
                val start = lines[activeIndex].startMs
                val end = resolveLineEndMs(lines, activeIndex)
                val duration = maxOf(1L, end - start)
                val shouldPreload = activeIndex == 0 ||
                    positionMs >= start + PRELOAD_HOLD_MS ||
                    positionMs >= start + (duration * 2L / 5L)
                val nextIndex = if (activeIndex + 1 < lines.size) activeIndex + 1 else -1
                if (activeIndex % 2 == 0) {
                    topIndex = activeIndex
                    bottomIndex = if (shouldPreload) nextIndex else activeIndex - 1
                    topActive = true
                    bottomActive = false
                } else {
                    topIndex = if (shouldPreload) nextIndex else activeIndex - 1
                    bottomIndex = activeIndex
                    topActive = false
                    bottomActive = true
                }
            }
        }
        val (dots, alignRight) = computeCountdown(lines, activeIndex, positionMs, isPlaying)
        return SlotState(topIndex, bottomIndex, topActive, bottomActive, dots, alignRight)
    }

    private fun resolveInterludeSlot(lines: List<LyricLine>, activeIndex: Int, positionMs: Long): Pair<Int, Int>? {
        if (activeIndex >= lines.size - 1) return null
        val current = lines[activeIndex]
        val nextIndex = activeIndex + 1
        val next = lines[nextIndex]
        val currentEnd = current.endMs?.takeIf { it > current.startMs } ?: (current.startMs + 3000L)
        if (next.startMs - currentEnd < INTERLUDE_HIDE_MIN_GAP_MS) return null
        if (positionMs >= currentEnd + INTERLUDE_HOLD_AFTER_END_MS && positionMs < next.startMs - INTRO_LEAD_IN_MS) {
            return -1 to -1
        }
        if (positionMs >= next.startMs - INTRO_LEAD_IN_MS && positionMs < next.startMs) {
            val afterNextIndex = if (nextIndex + 1 < lines.size) nextIndex + 1 else -1
            return if (nextIndex % 2 == 0) {
                nextIndex to afterNextIndex
            } else {
                afterNextIndex to nextIndex
            }
        }
        return null
    }

    fun resolveLineEndMs(lines: List<LyricLine>, index: Int, fallbackDurationMs: Long = 0L): Long {
        val line = lines.getOrNull(index) ?: return 0L
        val explicit = line.endMs
        if (explicit != null && explicit > line.startMs) return explicit
        val next = lines.getOrNull(index + 1)
        if (next != null && next.startMs > line.startMs) return next.startMs
        if (fallbackDurationMs > line.startMs) return fallbackDurationMs
        return line.startMs + DEFAULT_LINE_DURATION_MS
    }

    fun findActiveIndex(lines: List<LyricLine>, positionMs: Long): Int {
        var low = 0
        var high = lines.size - 1
        var result = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].startMs <= positionMs) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }

    private fun computeCountdown(
        lines: List<LyricLine>,
        activeIndex: Int,
        positionMs: Long,
        isPlaying: Boolean,
    ): Pair<Int, Boolean> {
        if (!isPlaying || lines.isEmpty()) return 0 to false
        val firstStart = lines.first().startMs
        if (firstStart >= 3000L && positionMs < firstStart && positionMs >= firstStart - COUNTDOWN_LEAD_IN_MS) {
            return remainingToDots(firstStart - positionMs) to false
        }
        if (activeIndex >= 0 && activeIndex < lines.size - 1) {
            val current = lines[activeIndex]
            val nextIndex = activeIndex + 1
            val next = lines[nextIndex]
            val currentEnd = current.endMs?.takeIf { it > current.startMs } ?: (current.startMs + 3000L)
            if (next.startMs - currentEnd >= INTERLUDE_COUNTDOWN_MIN_GAP_MS &&
                positionMs >= currentEnd &&
                positionMs >= next.startMs - COUNTDOWN_LEAD_IN_MS &&
                positionMs < next.startMs
            ) {
                return remainingToDots(next.startMs - positionMs) to (nextIndex % 2 == 1)
            }
        }
        return 0 to false
    }

    private fun remainingToDots(remainMs: Long): Int = when {
        remainMs > 3000L -> 1
        remainMs > 2000L -> 2
        remainMs > 1000L -> 3
        else -> 4
    }
}
