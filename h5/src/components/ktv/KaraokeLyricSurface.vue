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
            v-if="topIsActive && topLine"
            ref="topSweepEl"
            class="sweep-fill"
          >
            {{ topLine.text }}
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
            v-if="bottomIsActive && bottomLine"
            ref="bottomSweepEl"
            class="sweep-fill"
          >
            {{ bottomLine.text }}
          </span>
        </span>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'

const PRELOAD_HOLD_MS = 500
const DEFAULT_LINE_DURATION_MS = 4500
const INTRO_LEAD_IN_MS = 10000
const INTERLUDE_HIDE_MIN_GAP_MS = 12000
const INTERLUDE_HOLD_AFTER_END_MS = 1500
const COUNTDOWN_LEAD_IN_MS = 4000
const INTERLUDE_COUNTDOWN_MIN_GAP_MS = 8000
const MAX_MEDIA_EXTRAPOLATION_MS = 120
const MAX_FALLBACK_EXTRAPOLATION_MS = 1500
const SWEEP_BLEED_PX = 20

const props = defineProps({
  lyricLines: { type: Array, default: () => [] },
  positionMs: { type: Number, default: 0 },
  isPlaying: { type: Boolean, default: false },
  getMediaTimeMs: { type: Function, default: null }
})

const surfaceEl = ref(null)
const topSweepEl = ref(null)
const bottomSweepEl = ref(null)
const containerWidth = ref(0)
const baseFontPx = ref(56)
let resizeObserver = null
let measureCtx = null
let lastMeasuredFontPx = 0
let rafId = null

function nowMs() {
  return typeof performance !== 'undefined' && typeof performance.now === 'function'
    ? performance.now()
    : Date.now()
}

// 60fps 高精度时钟锚点（不驱动全局响应式渲染，仅通过 rAF 直接写 DOM clip-path）
let anchorPosMs = Number(props.positionMs) || 0
let anchorWallMs = nowMs()
let lastMediaMs = null
let lastMediaChangeWallMs = 0
let currentRenderedPosMs = anchorPosMs

function getMeasureCtx() {
  const fontPx = Math.max(24, Math.round(baseFontPx.value || 56))
  if (measureCtx && lastMeasuredFontPx === fontPx) return measureCtx
  if (typeof document === 'undefined') return null
  try {
    if (!measureCtx) {
      const canvas = document.createElement('canvas')
      measureCtx = canvas?.getContext?.('2d') || null
    }
    if (measureCtx) {
      measureCtx.font = `900 italic ${fontPx}px "PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", sans-serif`
      lastMeasuredFontPx = fontPx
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
  return width * (baseFontPx.value || 56)
}

function lineWrapStyle(text) {
  const raw = String(text || '')
  if (!raw || !containerWidth.value) return undefined
  const padTotal = containerWidth.value >= 900 ? 48 : 24
  const avail = Math.max(200, containerWidth.value - padTotal)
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

const lineAnchorsCache = computed(() => {
  const lines = props.lyricLines || []
  return lines.map((line, index) => {
    const start = lineStartMs(line)
    const end = lineEndMs(lines, index)
    if (!Array.isArray(line?.words) || line.words.length === 0) {
      return { start, end, totalWidth: 0, words: null }
    }
    const words = []
    let cum = 0
    for (let i = 0; i < line.words.length; i++) {
      const w = line.words[i]
      const width = Math.max(1, measureTextWidth(w?.text || ' '))
      const wStart = Number(w?.startMs ?? w?.time ?? start)
      const nextWord = line.words[i + 1]
      const wEnd = nextWord ? Number(nextWord?.startMs ?? nextWord?.time ?? end) : end
      words.push({ wStart, wEnd, width, startX: cum })
      cum += width
    }
    return { start, end, totalWidth: Math.max(1, cum), words }
  })
})

function computeExplicitOrFallbackEndMs(line) {
  const start = lineStartMs(line)
  const explicitEnd = Number(line?.endMs)
  return Number.isFinite(explicitEnd) && explicitEnd > start ? explicitEnd : start + 3000
}

function computeSlotState(pos) {
  const lines = props.lyricLines
  if (!lines || !lines.length) {
    return { topIdx: -1, bottomIdx: -1, topActive: false, bottomActive: false, dots: 0, align: 'left' }
  }
  const idx = findCurrentIndex(lines, pos)
  let topIdx = -1
  let bottomIdx = -1
  let topActive = false
  let bottomActive = false

  if (idx < 0) {
    const firstStart = lineStartMs(lines[0])
    if (pos >= firstStart - INTRO_LEAD_IN_MS) {
      topIdx = 0
      bottomIdx = lines.length > 1 ? 1 : -1
    }
  } else {
    let handledInterlude = false
    if (idx < lines.length - 1) {
      const curEnd = computeExplicitOrFallbackEndMs(lines[idx])
      const nextIdx = idx + 1
      const nextStart = lineStartMs(lines[nextIdx])
      if (nextStart - curEnd >= INTERLUDE_HIDE_MIN_GAP_MS) {
        if (pos >= curEnd + INTERLUDE_HOLD_AFTER_END_MS && pos < nextStart - INTRO_LEAD_IN_MS) {
          topIdx = -1
          bottomIdx = -1
          handledInterlude = true
        } else if (pos >= nextStart - INTRO_LEAD_IN_MS && pos < nextStart) {
          const afterNextIdx = nextIdx + 1 < lines.length ? nextIdx + 1 : -1
          if (nextIdx % 2 === 0) {
            topIdx = nextIdx
            bottomIdx = afterNextIdx
          } else {
            bottomIdx = nextIdx
            topIdx = afterNextIdx
          }
          handledInterlude = true
        }
      }
    }
    if (!handledInterlude) {
      const start = lineStartMs(lines[idx])
      const end = lineEndMs(lines, idx)
      const dur = Math.max(1, end - start)
      const shouldPreload = idx === 0
        || pos >= start + PRELOAD_HOLD_MS
        || pos >= start + dur * 0.4
      const nextIdx = idx + 1 < lines.length ? idx + 1 : -1
      if (idx % 2 === 0) {
        topIdx = idx
        bottomIdx = shouldPreload ? nextIdx : idx - 1
        topActive = true
      } else {
        topIdx = shouldPreload ? nextIdx : idx - 1
        bottomIdx = idx
        bottomActive = true
      }
    }
  }

  let dots = 0
  let align = 'left'
  if (props.isPlaying) {
    const firstStart = lineStartMs(lines[0])
    if (firstStart >= 3000 && pos < firstStart && pos >= firstStart - COUNTDOWN_LEAD_IN_MS) {
      const remainMs = firstStart - pos
      dots = remainMs > 3000 ? 1 : remainMs > 2000 ? 2 : remainMs > 1000 ? 3 : 4
      align = 'left'
    } else if (idx >= 0 && idx < lines.length - 1) {
      const cur = lines[idx]
      const nextIdx = idx + 1
      const next = lines[nextIdx]
      const curEnd = computeExplicitOrFallbackEndMs(cur)
      const nextStart = lineStartMs(next)
      if (nextStart - curEnd >= INTERLUDE_COUNTDOWN_MIN_GAP_MS && pos >= curEnd && pos >= nextStart - COUNTDOWN_LEAD_IN_MS && pos < nextStart) {
        const remainMs = nextStart - pos
        dots = remainMs > 3000 ? 1 : remainMs > 2000 ? 2 : remainMs > 1000 ? 3 : 4
        align = nextIdx % 2 === 0 ? 'left' : 'right'
      }
    }
  }

  return { topIdx, bottomIdx, topActive, bottomActive, dots, align }
}

const slotState = ref(computeSlotState(props.positionMs))

function syncDiscreteState(pos) {
  const next = computeSlotState(pos)
  const cur = slotState.value
  if (
    cur.topIdx !== next.topIdx
    || cur.bottomIdx !== next.bottomIdx
    || cur.topActive !== next.topActive
    || cur.bottomActive !== next.bottomActive
    || cur.dots !== next.dots
    || cur.align !== next.align
  ) {
    slotState.value = next
    return true
  }
  return false
}

const topLine = computed(() => {
  const idx = slotState.value.topIdx
  return idx >= 0 && idx < props.lyricLines.length ? props.lyricLines[idx] : null
})

const bottomLine = computed(() => {
  const idx = slotState.value.bottomIdx
  return idx >= 0 && idx < props.lyricLines.length ? props.lyricLines[idx] : null
})

const topIsActive = computed(() => slotState.value.topActive)
const bottomIsActive = computed(() => slotState.value.bottomActive)
const countdownProgress = computed(() => slotState.value.dots)
const countdownAlign = computed(() => slotState.value.align)

function computeSweepPercent(index, pos) {
  const meta = lineAnchorsCache.value[index]
  if (!meta) return 0
  if (pos <= meta.start) return 0
  if (pos >= meta.end) return 100

  // 1. 逐字增强 LRC：使用预缓存字宽锚点 O(N) 纯数值计算（零 measureText / 零分配）
  if (meta.words && meta.words.length > 0) {
    let sungWidth = 0
    for (let i = 0; i < meta.words.length; i++) {
      const w = meta.words[i]
      if (pos >= w.wEnd) {
        sungWidth = w.startX + w.width
      } else if (pos > w.wStart) {
        const frac = (pos - w.wStart) / Math.max(1, w.wEnd - w.wStart)
        sungWidth = w.startX + w.width * Math.max(0, Math.min(1, frac))
        break
      } else {
        break
      }
    }
    return Math.max(0, Math.min(100, (sungWidth / meta.totalWidth) * 100))
  }

  // 2. 传统行级 LRC：按行起止毫秒匀速平滑扫光
  const duration = Math.max(1, meta.end - meta.start)
  return Math.max(0, Math.min(100, ((pos - meta.start) / duration) * 100))
}

function formatSweepClipPath(percent) {
  if (percent <= 0) return `inset(-${SWEEP_BLEED_PX}px 100% -${SWEEP_BLEED_PX}px -${SWEEP_BLEED_PX}px)`
  if (percent >= 100) return `inset(-${SWEEP_BLEED_PX}px -${SWEEP_BLEED_PX}px -${SWEEP_BLEED_PX}px -${SWEEP_BLEED_PX}px)`
  const rightPct = Number((100 - percent).toFixed(3))
  return `inset(-${SWEEP_BLEED_PX}px ${rightPct}% -${SWEEP_BLEED_PX}px -${SWEEP_BLEED_PX}px)`
}

function applySweepDom(pos) {
  const cur = slotState.value
  if (topSweepEl.value) {
    const pct = cur.topActive ? computeSweepPercent(cur.topIdx, pos) : 0
    topSweepEl.value.style.clipPath = formatSweepClipPath(pct)
    topSweepEl.value.style.visibility = pct > 0 ? 'visible' : 'hidden'
  }
  if (bottomSweepEl.value) {
    const pct = cur.bottomActive ? computeSweepPercent(cur.bottomIdx, pos) : 0
    bottomSweepEl.value.style.clipPath = formatSweepClipPath(pct)
    bottomSweepEl.value.style.visibility = pct > 0 ? 'visible' : 'hidden'
  }
}

function samplePlaybackPosMs(now) {
  if (props.isPlaying && typeof props.getMediaTimeMs === 'function') {
    const mediaMs = props.getMediaTimeMs()
    if (typeof mediaMs === 'number' && Number.isFinite(mediaMs) && mediaMs >= 0) {
      if (lastMediaMs === null || Math.abs(mediaMs - lastMediaMs) >= 0.5) {
        lastMediaMs = mediaMs
        lastMediaChangeWallMs = now
        anchorPosMs = mediaMs
        anchorWallMs = now
        return mediaMs
      }
      // 硬件解码器两帧之间若返回相同 currentTime，短窗内用单调时钟平滑外推，确保 60fps 丝滑无顿挫
      const extrapolated = Math.min(MAX_MEDIA_EXTRAPOLATION_MS, Math.max(0, now - lastMediaChangeWallMs))
      return mediaMs + extrapolated
    }
  }
  if (!props.isPlaying) return anchorPosMs
  const delta = Math.max(0, Math.min(MAX_FALLBACK_EXTRAPOLATION_MS, now - anchorWallMs))
  return anchorPosMs + delta
}

function applyFrame(pos) {
  currentRenderedPosMs = pos
  const changed = syncDiscreteState(pos)
  if (changed) {
    nextTick(() => applySweepDom(currentRenderedPosMs))
  } else {
    applySweepDom(pos)
  }
}

function stopRaf() {
  if (rafId != null && typeof cancelAnimationFrame === 'function') {
    cancelAnimationFrame(rafId)
  }
  rafId = null
}

function tickRaf() {
  rafId = null
  if (!props.isPlaying || (typeof document !== 'undefined' && document.hidden)) return
  if (props.lyricLines && props.lyricLines.length) {
    applyFrame(samplePlaybackPosMs(nowMs()))
  }
  if (props.isPlaying && typeof requestAnimationFrame === 'function') {
    rafId = requestAnimationFrame(tickRaf)
  }
}

function startRaf() {
  if (rafId != null) return
  if (!props.isPlaying || !props.lyricLines?.length) return
  if (typeof document !== 'undefined' && document.hidden) return
  if (typeof requestAnimationFrame !== 'function') return
  rafId = requestAnimationFrame(tickRaf)
}

function resetClockToProp(pos, { force = false } = {}) {
  const safePos = Number.isFinite(Number(pos)) ? Math.max(0, Number(pos)) : 0
  const now = nowMs()
  // 当播放器实时媒体时钟在线且与低频上报值偏差小于 250ms 时，避免 900ms 周期上报引发微回跳抖动
  if (!force && props.isPlaying && typeof props.getMediaTimeMs === 'function') {
    const mediaMs = props.getMediaTimeMs()
    if (typeof mediaMs === 'number' && Number.isFinite(mediaMs) && mediaMs >= 0 && Math.abs(mediaMs - safePos) < 250) {
      return
    }
  }
  anchorPosMs = safePos
  anchorWallMs = now
  lastMediaMs = null
  lastMediaChangeWallMs = now
  applyFrame(safePos)
}

watch(() => props.positionMs, (pos) => {
  resetClockToProp(pos)
})

watch([() => props.lyricLines, () => props.isPlaying], () => {
  resetClockToProp(props.positionMs, { force: true })
  if (props.isPlaying) startRaf()
  else stopRaf()
})

function onVisibilityChange() {
  if (typeof document !== 'undefined' && document.hidden) {
    stopRaf()
  } else if (props.isPlaying) {
    resetClockToProp(samplePlaybackPosMs(nowMs()), { force: true })
    startRaf()
  }
}

function syncWidth() {
  containerWidth.value = surfaceEl.value?.clientWidth || 0
  if (typeof window !== 'undefined' && typeof window.getComputedStyle === 'function') {
    const lineEl = surfaceEl.value?.querySelector?.('.lyric-line')
    const computedPx = lineEl ? parseFloat(window.getComputedStyle(lineEl).fontSize) : NaN
    if (Number.isFinite(computedPx) && computedPx >= 16) {
      baseFontPx.value = computedPx
      return
    }
  }
  baseFontPx.value = containerWidth.value > 0 && containerWidth.value < 900 ? 40 : 56
}

onMounted(() => {
  syncWidth()
  applySweepDom(currentRenderedPosMs)
  if (typeof ResizeObserver !== 'undefined' && surfaceEl.value) {
    resizeObserver = new ResizeObserver(syncWidth)
    resizeObserver.observe(surfaceEl.value)
  }
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', onVisibilityChange)
  }
  startRaf()
})

onBeforeUnmount(() => {
  stopRaf()
  if (typeof document !== 'undefined') {
    document.removeEventListener('visibilitychange', onVisibilityChange)
  }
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
  gap: 12px;
  width: 100%;
  padding: 46px 24px 14px;
  overflow: visible;
}

.lyric-line {
  position: relative;
  font-size: clamp(46px, 4.4vw, 68px);
  line-height: 1.18;
  font-weight: 900;
  font-style: italic;
  letter-spacing: 1.4px;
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

/* 未唱：纯白字 + 等比厚黑描边，强对比压制任何明亮 MV 画面 */
.text-pending {
  display: inline-block;
  color: #ffffff;
  paint-order: stroke fill;
  -webkit-text-stroke: 0.14em rgba(0, 0, 0, 0.92);
  text-shadow: 0 3px 12px rgba(0, 0, 0, 0.88);
}

/* 已唱：经典 KTV 亮蓝 #29A9FF + 深蓝外描边 + GPU 独立合成层（无 transition 冲突，60fps 丝滑扫光） */
.sweep-fill {
  position: absolute;
  top: 0;
  left: 0;
  color: #29a9ff;
  white-space: nowrap;
  pointer-events: none;
  paint-order: stroke fill;
  -webkit-text-stroke: 0.14em #0b2442;
  text-shadow:
    0 0 14px rgba(41, 169, 255, 0.58),
    0 3px 12px rgba(0, 0, 0, 0.88);
  will-change: clip-path;
  transform: translateZ(0);
}

.lyric-line.empty {
  visibility: hidden;
}

@media (max-width: 899px) {
  .lyric-line {
    font-size: clamp(32px, 4.8vw, 48px);
    letter-spacing: 1px;
  }
  .karaoke-duo-stage {
    padding: 36px 12px 10px;
    gap: 6px;
  }
}

@media (max-height: 520px) {
  .lyric-line {
    font-size: clamp(30px, 9.2vh, 46px);
    letter-spacing: 1px;
  }
  .karaoke-duo-stage {
    padding: 34px 16px 8px;
    gap: 4px;
  }
}

.karaoke-countdown {
  position: absolute;
  top: 10px;
  display: flex;
  align-items: center;
  gap: 12px;
  z-index: 10;
  pointer-events: none;
}

.karaoke-countdown.align-left {
  left: 24px;
}

.karaoke-countdown.align-right {
  right: 24px;
}

@media (max-width: 899px) {
  .karaoke-countdown.align-left {
    left: 12px;
  }
  .karaoke-countdown.align-right {
    right: 12px;
  }
  .countdown-dot {
    width: 14px;
    height: 14px;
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
