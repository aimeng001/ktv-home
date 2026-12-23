<template>
  <div ref="surfaceEl" class="karaoke-surface" role="region" aria-label="双行卡拉OK歌词">
    <div v-if="lyricLines && lyricLines.length" class="karaoke-duo-stage">
      <!-- 前奏与间奏 4 颗节奏倒计时圆点（停靠首行左上方，不遮挡歌词） -->
      <div
        v-if="countdownProgress > 0"
        class="karaoke-countdown"
        :class="countdownAlign === 'right' ? 'align-right' : 'align-left'"
        aria-label="准备倒计时"
      >
        <span
          v-for="dot in 4"
          :key="dot"
          class="countdown-dot"
          :class="{ active: dot <= countdownProgress }"
        />
      </div>

      <!-- 经典包厢奇偶固定双槽位：上行左对齐（第 1/3/5…句），下行右对齐（第 2/4/6…句） -->
      <div
        class="lyric-line slot-top"
        :class="{ active: topIsActive, next: !topIsActive, empty: !topLine }"
      >
        <span class="lyric-text-wrap" :style="lineWrapStyle(topLine?.text)">
          <span class="text-pending">{{ topLine?.text || '\u00A0' }}</span>
          <span
            v-if="topIsActive && topSweepPercent > 0"
            class="sweep-fill"
            :style="{ clipPath: `inset(0 ${100 - topSweepPercent}% 0 0)` }"
          >
            {{ topLine?.text || '' }}
          </span>
        </span>
      </div>

      <div
        class="lyric-line slot-bottom"
        :class="{ active: bottomIsActive, next: !bottomIsActive, empty: !bottomLine }"
      >
        <span class="lyric-text-wrap" :style="lineWrapStyle(bottomLine?.text)">
          <span class="text-pending">{{ bottomLine?.text || '\u00A0' }}</span>
          <span
            v-if="bottomIsActive && bottomSweepPercent > 0"
            class="sweep-fill"
            :style="{ clipPath: `inset(0 ${100 - bottomSweepPercent}% 0 0)` }"
          >
            {{ bottomLine?.text || '' }}
          </span>
        </span>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'

const PRELOAD_HOLD_MS = 500
const DEFAULT_LINE_DURATION_MS = 4500

const props = defineProps({
  lyricLines: { type: Array, default: () => [] },
  positionMs: { type: Number, default: 0 },
  isPlaying: { type: Boolean, default: false }
})

const surfaceEl = ref(null)
const containerWidth = ref(0)
let resizeObserver = null
let measureCtx = null

function getMeasureCtx() {
  if (measureCtx) return measureCtx
  if (typeof document === 'undefined') return null
  try {
    const canvas = document.createElement('canvas')
    const ctx = canvas?.getContext?.('2d')
    if (ctx) {
      ctx.font = '800 italic 38px "PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", sans-serif'
      measureCtx = ctx
    }
  } catch {
    return null
  }
  return measureCtx
}

function estimateCharWidth(ch) {
  const code = ch.codePointAt(0) || 0
  if (code <= 0x20) return 0.35
  if (code <= 0x7f) return 0.58
  return 1.0
}

function measureTextWidth(text) {
  const value = String(text || '')
  if (!value) return 0
  const ctx = getMeasureCtx()
  if (ctx) {
    return Math.max(0, ctx.measureText(value).width)
  }
  let width = 0
  for (const ch of value) {
    width += estimateCharWidth(ch)
  }
  return width * 38
}

function lineWrapStyle(text) {
  const raw = String(text || '')
  if (!raw || !containerWidth.value) return undefined
  const avail = Math.max(200, containerWidth.value - 96)
  const w = measureTextWidth(raw)
  if (w <= avail) return undefined
  const scale = Math.max(0.55, Math.min(1, avail / w))
  return { fontSize: `${Math.round(scale * 100)}%` }
}

function lineStartMs(line) {
  const val = Number(line?.startMs ?? line?.time ?? 0)
  return Number.isFinite(val) ? val : 0
}

function lineEndMs(lines, index) {
  const line = lines?.[index]
  if (!line) return 0
  const start = lineStartMs(line)
  const explicitEnd = Number(line.endMs)
  if (Number.isFinite(explicitEnd) && explicitEnd > start) return explicitEnd
  const nextLine = lines?.[index + 1]
  if (nextLine) {
    const nextStart = lineStartMs(nextLine)
    if (nextStart > start) return nextStart
  }
  return start + DEFAULT_LINE_DURATION_MS
}

function findCurrentIndex(lines, pos) {
  if (!lines || !lines.length) return -1
  let low = 0
  let high = lines.length - 1
  let result = -1

  while (low <= high) {
    const mid = (low + high) >> 1
    if (lineStartMs(lines[mid]) <= pos) {
      result = mid
      low = mid + 1
    } else {
      high = mid - 1
    }
  }
  return result
}

const activeIndex = computed(() => findCurrentIndex(props.lyricLines, props.positionMs))

/**
 * 经典 KTV 包厢奇偶固定双槽位调度：
 * - 上行（偶数索引 0,2,4…）左对齐
 * - 下行（奇数索引 1,3,5…）右对齐
 * - 正在唱的行绝不跳换槽位；上一句保留约 500ms 后再预加载下一待唱句
 */
const slotIndices = computed(() => {
  const lines = props.lyricLines
  if (!lines || !lines.length) {
    return { topIdx: -1, bottomIdx: -1, topActive: false, bottomActive: false }
  }
  const idx = activeIndex.value
  if (idx < 0) {
    return { topIdx: 0, bottomIdx: lines.length > 1 ? 1 : -1, topActive: false, bottomActive: false }
  }
  const start = lineStartMs(lines[idx])
  const end = lineEndMs(lines, idx)
  const dur = Math.max(1, end - start)
  const shouldPreload = idx === 0
    || props.positionMs >= start + PRELOAD_HOLD_MS
    || props.positionMs >= start + dur * 0.4
  const hasNext = idx + 1 < lines.length
  const nextIdx = hasNext ? idx + 1 : -1

  if (idx % 2 === 0) {
    return {
      topIdx: idx,
      bottomIdx: shouldPreload ? nextIdx : idx - 1,
      topActive: true,
      bottomActive: false
    }
  }
  return {
    topIdx: shouldPreload ? nextIdx : idx - 1,
    bottomIdx: idx,
    topActive: false,
    bottomActive: true
  }
})

const topLine = computed(() => {
  const idx = slotIndices.value.topIdx
  return idx >= 0 && idx < props.lyricLines.length ? props.lyricLines[idx] : null
})

const bottomLine = computed(() => {
  const idx = slotIndices.value.bottomIdx
  return idx >= 0 && idx < props.lyricLines.length ? props.lyricLines[idx] : null
})

const topIsActive = computed(() => slotIndices.value.topActive)
const bottomIsActive = computed(() => slotIndices.value.bottomActive)

function computeSweepPercent(index) {
  if (index < 0 || index >= props.lyricLines.length) return 0
  const line = props.lyricLines[index]
  if (!line) return 0
  const start = lineStartMs(line)
  const end = lineEndMs(props.lyricLines, index)
  const pos = props.positionMs

  if (pos <= start) return 0
  if (pos >= end) return 100

  // 1. 逐字增强 LRC：按真实字宽比例精确扫光（Canvas measureText 兜底字符宽权重）
  if (Array.isArray(line.words) && line.words.length > 0) {
    const widths = line.words.map(w => Math.max(1, measureTextWidth(w?.text || ' ')))
    const totalWidth = widths.reduce((sum, w) => sum + w, 0)
    let sungWidth = 0
    for (let i = 0; i < line.words.length; i++) {
      const w = line.words[i]
      const wStart = Number(w?.startMs ?? w?.time ?? start)
      const nextWord = line.words[i + 1]
      const wEnd = nextWord ? Number(nextWord?.startMs ?? nextWord?.time ?? end) : end
      if (pos >= wEnd) {
        sungWidth += widths[i]
      } else if (pos > wStart) {
        const frac = (pos - wStart) / Math.max(1, wEnd - wStart)
        sungWidth += widths[i] * Math.max(0, Math.min(1, frac))
        break
      } else {
        break
      }
    }
    return Math.max(0, Math.min(100, Math.round((sungWidth / Math.max(1, totalWidth)) * 1000) / 10))
  }

  // 2. 传统行级 LRC：按行起止毫秒匀速平滑扫光
  const duration = Math.max(1, end - start)
  const ratio = (pos - start) / duration
  return Math.max(0, Math.min(100, Math.round(ratio * 1000) / 10))
}

const topSweepPercent = computed(() => topIsActive.value ? computeSweepPercent(slotIndices.value.topIdx) : 0)
const bottomSweepPercent = computed(() => bottomIsActive.value ? computeSweepPercent(slotIndices.value.bottomIdx) : 0)

/**
 * 4 颗准备倒计时圆点：
 * - 前奏：首句 >= 3s 且在首句前 4s 内
 * - 间奏：两句间隔 >= 8s 且在下一句前 4s 内
 */
const countdownInfo = computed(() => {
  if (!props.isPlaying || !props.lyricLines || !props.lyricLines.length) {
    return { dots: 0, align: 'left' }
  }
  const pos = props.positionMs
  const first = props.lyricLines[0]
  const firstStart = lineStartMs(first)

  if (firstStart >= 3000 && pos < firstStart && pos >= firstStart - 4000) {
    const remainMs = firstStart - pos
    const dots = remainMs > 3000 ? 1 : remainMs > 2000 ? 2 : remainMs > 1000 ? 3 : 4
    return { dots, align: 'left' }
  }

  if (activeIndex.value >= 0 && activeIndex.value < props.lyricLines.length - 1) {
    const cur = props.lyricLines[activeIndex.value]
    const nextIdx = activeIndex.value + 1
    const next = props.lyricLines[nextIdx]
    const explicitCurEnd = Number(cur?.endMs)
    const curEnd = Number.isFinite(explicitCurEnd) && explicitCurEnd > lineStartMs(cur)
      ? explicitCurEnd
      : lineStartMs(cur) + 3000
    const nextStart = lineStartMs(next)
    if (nextStart - curEnd >= 8000 && pos >= curEnd && pos >= nextStart - 4000 && pos < nextStart) {
      const remainMs = nextStart - pos
      const dots = remainMs > 3000 ? 1 : remainMs > 2000 ? 2 : remainMs > 1000 ? 3 : 4
      return { dots, align: nextIdx % 2 === 0 ? 'left' : 'right' }
    }
  }

  return { dots: 0, align: 'left' }
})

const countdownProgress = computed(() => countdownInfo.value.dots)
const countdownAlign = computed(() => countdownInfo.value.align)

function syncWidth() {
  containerWidth.value = surfaceEl.value?.clientWidth || 0
}

onMounted(() => {
  syncWidth()
  if (typeof ResizeObserver !== 'undefined' && surfaceEl.value) {
    resizeObserver = new ResizeObserver(syncWidth)
    resizeObserver.observe(surfaceEl.value)
  }
})

onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  resizeObserver = null
})
</script>

<style scoped>
.karaoke-surface {
  width: 100%;
  pointer-events: none;
  user-select: none;
}

.karaoke-duo-stage {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 10px;
  width: 100%;
  padding: 28px 48px 0;
}

.lyric-line {
  position: relative;
  font-size: 38px;
  line-height: 1.24;
  font-weight: 900;
  font-style: italic;
  letter-spacing: 1.2px;
  white-space: nowrap;
  transition: opacity 0.18s ease;
}

.lyric-line.slot-top {
  align-self: flex-start;
  text-align: left;
}

.lyric-line.slot-bottom {
  align-self: flex-end;
  text-align: right;
}

.lyric-line.next {
  opacity: 0.92;
}

.lyric-line.active {
  opacity: 1;
}

.lyric-text-wrap {
  position: relative;
  display: inline-block;
  white-space: nowrap;
}

/* 未唱：纯白字 + 厚黑描边，强对比压制任何明亮 MV 画面 */
.text-pending {
  display: inline-block;
  color: #ffffff;
  paint-order: stroke fill;
  -webkit-text-stroke: 5px rgba(0, 0, 0, 0.92);
  text-shadow: 0 3px 10px rgba(0, 0, 0, 0.85);
}

/* 已唱：经典 KTV 亮蓝 #29A9FF +  crisp 白色内描边 + 深黑外阴影 */
.sweep-fill {
  position: absolute;
  top: 0;
  left: 0;
  color: #29a9ff;
  white-space: nowrap;
  pointer-events: none;
  contain: layout style;
  paint-order: stroke fill;
  -webkit-text-stroke: 5px #0b2442;
  text-shadow:
    0 0 12px rgba(41, 169, 255, 0.55),
    0 3px 10px rgba(0, 0, 0, 0.85);
  transition: clip-path 0.05s linear;
}

.lyric-line.empty {
  visibility: hidden;
}

@media (max-width: 899px) {
  .lyric-line {
    font-size: 24px;
  }
  .text-pending,
  .sweep-fill {
    -webkit-text-stroke-width: 3px;
  }
  .karaoke-duo-stage {
    padding: 24px 16px 0;
    gap: 6px;
  }
}

.karaoke-countdown {
  position: absolute;
  top: 0;
  display: flex;
  align-items: center;
  gap: 12px;
  z-index: 10;
  pointer-events: none;
}

.karaoke-countdown.align-left {
  left: 48px;
}

.karaoke-countdown.align-right {
  right: 48px;
}

@media (max-width: 899px) {
  .karaoke-countdown.align-left {
    left: 16px;
  }
  .karaoke-countdown.align-right {
    right: 16px;
  }
}

.countdown-dot {
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: rgba(255, 255, 255, 0.24);
  border: 2px solid rgba(0, 0, 0, 0.65);
  box-shadow: 0 0 8px rgba(0, 0, 0, 0.65);
  transition: transform 0.18s cubic-bezier(0.34, 1.56, 0.64, 1), background-color 0.18s ease, border-color 0.18s ease;
}

.countdown-dot.active {
  background: #29a9ff;
  border-color: #ffffff;
  box-shadow: 0 0 14px rgba(41, 169, 255, 0.95), 0 0 26px rgba(41, 169, 255, 0.55);
  transform: scale(1.25);
}
</style>
