/**
 * LRC 歌词解析模块（详设 H5-07）。
 * 支持标准逐行时间标签 [mm:ss.xx] 与逐字增强 LRC 格式 <mm:ss.xx>。
 *
 * LRC lyrics parsing module (H5-07).
 * Supports standard line-level timestamps [mm:ss.xx] and word-level enhanced LRC <mm:ss.xx>.
 */

const LINE_TAG = /\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]/g
const WORD_TAG = /<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>/g
const OFFSET_TAG = /^\s*\[offset\s*:\s*([+-]?\d+)\s*]\s*$/i

function toMillis(minStr, secStr, fracStr) {
  const min = parseInt(minStr, 10)
  const sec = parseInt(secStr, 10)
  const frac = fracStr ? parseInt(fracStr.padEnd(3, '0').slice(0, 3), 10) : 0
  return min * 60000 + sec * 1000 + frac
}

/**
 * 将毫秒格式化为标准 LRC 时间戳 mm:ss.xxx。
 * @param {number} ms
 * @returns {string}
 */
export function formatLrcTime(ms) {
  const safe = Math.max(0, Math.round(Number(ms) || 0))
  const minutes = Math.floor(safe / 60000)
  const rem = safe % 60000
  const seconds = Math.floor(rem / 1000)
  const millis = rem % 1000
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}.${String(millis).padStart(3, '0')}`
}

/**
 * 提取标准 LRC 中的 [offset:±ms] 标签值（正数表示歌词提前，负数表示延后）。
 * @param {string} text
 * @returns {number}
 */
export function extractLrcOffsetMs(text) {
  if (!text) return 0
  let offsetMs = 0
  for (const raw of String(text).replace(/^\uFEFF/, '').split(/\r?\n/)) {
    const m = OFFSET_TAG.exec(raw)
    if (m) {
      offsetMs = parseInt(m[1], 10)
    }
  }
  return offsetMs
}

/**
 * 将 LRC 中所有行级 [mm:ss.xxx] 与逐字 <mm:ss.xxx> 时间戳整体平移 deltaMs 毫秒。
 * 若原文存在标准 [offset:X] 头，会一并折算进实际时间戳并移除旧 [offset:] 头。
 * @param {string} text
 * @param {number} deltaMs
 * @returns {string}
 */
export function shiftLrcTimestamps(text, deltaMs) {
  if (!text) return ''
  const clean = String(text).replace(/^\uFEFF/, '').replace(/\r\n/g, '\n').replace(/\r/g, '\n')
  const existingOffset = extractLrcOffsetMs(clean)
  const totalShift = Math.round(Number(deltaMs) || 0) - existingOffset
  if (totalShift === 0 && existingOffset === 0) return clean
  const lines = []
  for (const row of clean.split('\n')) {
    if (OFFSET_TAG.test(row)) continue
    const shiftedLine = row
      .replace(/\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]/g, (_, m, s, f) => `[${formatLrcTime(toMillis(m, s, f) + totalShift)}]`)
      .replace(/<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>/g, (_, m, s, f) => `<${formatLrcTime(toMillis(m, s, f) + totalShift)}>`)
    lines.push(shiftedLine)
  }
  return lines.join('\n')
}

/**
 * 解析 LRC 歌词文本，返回按时间排序的歌词行数组。
 * 每行包含 time（毫秒时间戳）、text（纯文本），逐字 LRC 额外包含 words（逐字时间数组）。
 * 支持标准 [offset:±ms] 标签（正数提前、负数延后）。
 *
 * Parse LRC lyrics text into a time-sorted array of lyric lines.
 * Each line contains time (ms timestamp), text (plain text); word-level LRC also includes words (word-level timing array).
 *
 * @param {string} text - LRC 歌词原始文本 / Raw LRC lyrics text
 * @returns {Array<{time: number, text: string, words?: Array<{time: number, text: string}>}>} 解析后的歌词行数组 / Parsed lyric lines array
 */
export function parseLrc(text) {
  if (!text) return []
  const offsetMs = extractLrcOffsetMs(text)
  const applyOffset = (ms) => Math.max(0, ms - offsetMs)
  const out = []
  for (const raw of String(text).replace(/^\uFEFF/, '').split(/\r?\n/)) {
    if (OFFSET_TAG.test(raw)) continue
    const times = []
    let m
    LINE_TAG.lastIndex = 0
    while ((m = LINE_TAG.exec(raw)) !== null) {
      times.push(applyOffset(toMillis(m[1], m[2], m[3])))
    }
    if (!times.length) continue
    const content = raw.replace(LINE_TAG, '').trim()
    if (!content) continue
    const wordMatches = [...content.matchAll(/<(?:(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?)>/g)]
    const wordToMs = (match) => applyOffset(toMillis(match[1], match[2], match[3]))
    const rawSegments = wordMatches.map((match, index) => {
      const start = wordToMs(match)
      const from = match.index + match[0].length
      const to = index + 1 < wordMatches.length ? wordMatches[index + 1].index : content.length
      return { time: start, text: content.slice(from, to) }
    })
    const trailingEmpty = rawSegments.length > 0 && rawSegments[rawSegments.length - 1].text === ''
    const trailingEndMs = trailingEmpty ? rawSegments[rawSegments.length - 1].time : undefined
    const words = rawSegments.filter(word => word.text)
    const plainText = content.replace(WORD_TAG, '')
    for (const t of times) {
      const line = { time: t, text: plainText }
      if (words.length) line.words = words
      if (trailingEndMs !== undefined && trailingEndMs > t) line.endMs = trailingEndMs
      out.push(line)
    }
  }
  out.sort((a, b) => a.time - b.time)
  return out
}
