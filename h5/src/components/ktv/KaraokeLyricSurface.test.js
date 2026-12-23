// @vitest-environment jsdom
import { beforeEach, afterEach, describe, expect, it } from 'vitest'
import { createApp, nextTick } from 'vue'
import KaraokeLyricSurface from './KaraokeLyricSurface.vue'
import { parseLrc } from '../../composables/lrc'

describe('KaraokeLyricSurface 经典 KTV 奇偶双槽位卡拉OK歌词', () => {
  let app
  let root

  beforeEach(() => {
    root = document.createElement('div')
    document.body.appendChild(root)
  })

  afterEach(() => {
    if (app) app.unmount()
    if (root?.parentNode) root.parentNode.removeChild(root)
  })

  it('空歌词时在起播与播放阶段保持干净画面', async () => {
    app = createApp(KaraokeLyricSurface, { lyricLines: [], positionMs: 0, isPlaying: false })
    app.mount(root)
    await nextTick()
    expect(root.textContent.trim()).toBe('')

    app.unmount()
    app = createApp(KaraokeLyricSurface, { lyricLines: [], positionMs: 4000, isPlaying: true })
    app.mount(root)
    await nextTick()
    expect(root.textContent.trim()).toBe('')
  })

  it('奇偶固定双槽位：唱第 1 句时上行激活、下行预备第 2 句', async () => {
    const lines = [
      { startMs: 1000, endMs: 5000, text: '第一句歌词唱响' },
      { startMs: 5500, endMs: 9000, text: '第二句歌词预备' },
      { startMs: 9500, endMs: 14000, text: '第三句歌词等待' }
    ]

    app = createApp(KaraokeLyricSurface, { lyricLines: lines, positionMs: 2000, isPlaying: true })
    app.mount(root)
    await nextTick()

    const top = root.querySelector('.slot-top')
    const bottom = root.querySelector('.slot-bottom')
    expect(top.classList.contains('active')).toBe(true)
    expect(top.textContent).toContain('第一句歌词唱响')
    expect(bottom.classList.contains('next')).toBe(true)
    expect(bottom.textContent).toContain('第二句歌词预备')
  })

  it('奇偶固定双槽位：刚切到第 2 句时下行激活且上行短暂保留第 1 句，过 500ms 后预加载第 3 句', async () => {
    const lines = [
      { startMs: 1000, endMs: 5000, text: '第一句' },
      { startMs: 5500, endMs: 9500, text: '第二句' },
      { startMs: 10000, endMs: 14000, text: '第三句' }
    ]

    app = createApp(KaraokeLyricSurface, { lyricLines: lines, positionMs: 5700, isPlaying: true })
    app.mount(root)
    await nextTick()
    expect(root.querySelector('.slot-bottom').classList.contains('active')).toBe(true)
    expect(root.querySelector('.slot-bottom').textContent).toContain('第二句')
    expect(root.querySelector('.slot-top').textContent).toContain('第一句')

    app.unmount()
    app = createApp(KaraokeLyricSurface, { lyricLines: lines, positionMs: 6200, isPlaying: true })
    app.mount(root)
    await nextTick()
    expect(root.querySelector('.slot-bottom').classList.contains('active')).toBe(true)
    expect(root.querySelector('.slot-top').textContent).toContain('第三句')
  })

  it('无逐字标签的传统 LRC 歌词，按起止时间线性计算扫光百分比', async () => {
    const lines = [
      { startMs: 1000, endMs: 5000, text: '匀速平滑推进中' },
      { startMs: 5000, endMs: 9000, text: '下一句待唱' }
    ]

    app = createApp(KaraokeLyricSurface, { lyricLines: lines, positionMs: 3000, isPlaying: true })
    app.mount(root)
    await nextTick()

    const sweepEl = root.querySelector('.slot-top .sweep-fill')
    expect(sweepEl).not.toBeNull()
    expect(sweepEl.getAttribute('style') || '').toContain('50%')
  })

  it('前奏首句开唱前 4 秒在左上方展示 4 颗倒计时圆点并随拍子点亮', async () => {
    const lines = [
      { startMs: 5000, endMs: 9000, text: '第一句开唱' },
      { startMs: 9500, endMs: 14000, text: '第二句' }
    ]

    app = createApp(KaraokeLyricSurface, { lyricLines: lines, positionMs: 1500, isPlaying: true })
    app.mount(root)
    await nextTick()

    const dotsContainer = root.querySelector('.karaoke-countdown')
    expect(dotsContainer).not.toBeNull()
    expect(dotsContainer.classList.contains('align-left')).toBe(true)
    expect(root.querySelectorAll('.countdown-dot.active').length).toBe(1)
  })

  it('播放中 Seek 离开倒计时区间时自动隐藏倒计时', async () => {
    const lines = [{ startMs: 5000, endMs: 9000, text: '第一句开唱' }]
    app = createApp(KaraokeLyricSurface, { lyricLines: lines, positionMs: 500, isPlaying: true })
    app.mount(root)
    await nextTick()
    expect(root.querySelector('.karaoke-countdown')).toBeNull()
  })

  it('兼容 parseLrc 输出的增强逐字与尾部 endMs 标签，精确逐字扫光', async () => {
    const parsed = parseLrc('[00:10.000]<00:10.000>晴<00:11.000>天<00:12.000>\n[00:14.000]微风吹过\n[00:20.000]最后一句')
    app = createApp(KaraokeLyricSurface, { lyricLines: parsed, positionMs: 10500, isPlaying: true })
    app.mount(root)
    await nextTick()

    expect(root.querySelector('.slot-top').textContent).toContain('晴天')
    expect(root.querySelector('.slot-bottom').textContent).toContain('微风吹过')
    const style = root.querySelector('.slot-top .sweep-fill').getAttribute('style') || ''
    expect(style).toContain('75%')
  })
})
