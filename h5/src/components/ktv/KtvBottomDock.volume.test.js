// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import { createPinia, setActivePinia } from 'pinia'

const { apiMock } = vi.hoisted(() => ({ apiMock: {} }))
vi.mock('../../api/client', () => ({ default: apiMock }))

import KtvBottomDock from './KtvBottomDock.vue'
import bottomDockSource from './KtvBottomDock.vue?raw'
import { usePlayerStore } from '../../stores/player'
import { VOLUME_STEP } from './ktvControlSteps'

describe('KtvBottomDock 音量步长', () => {
  let app
  let root
  let pinia

  beforeEach(() => {
    pinia = createPinia()
    setActivePinia(pinia)
    usePlayerStore().nowPlaying = { song: { hasVocalTrack: true } }
  })

  afterEach(() => {
    if (app) app.unmount()
    if (root) root.remove()
    app = null
    root = null
  })

  it('加减音量走同一个步长常量', async () => {
    const deltas = []
    root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp(KtvBottomDock, { onVolumeDelta: delta => deltas.push(delta) })
    app.use(pinia)
    app.mount(root)
    await nextTick()

    root.querySelector('button[aria-label="增加音量"]').click()
    root.querySelector('button[aria-label="减小音量"]').click()
    await nextTick()

    expect(deltas).toEqual([VOLUME_STEP, -VOLUME_STEP])
    expect(VOLUME_STEP).toBe(8)
  })

  it('底部 10 个 IKTV 按钮渲染白线 PNG 图标且音效按钮触发 open-mixer', async () => {
    let mixerOpened = false
    root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp(KtvBottomDock, { onOpenMixer: () => { mixerOpened = true } })
    app.use(pinia)
    app.mount(root)
    await nextTick()

    const buttons = root.querySelectorAll('.dock-circle')
    expect(buttons).toHaveLength(10)
    expect(root.querySelectorAll('.dock-circle .dock-png')).toHaveLength(9)
    expect(root.querySelectorAll('.dock-circle .dock-svg')).toHaveLength(1)

    const labels = Array.from(buttons).map(btn => btn.querySelector('span:last-child')?.textContent?.trim())
    expect(labels).toEqual(['播放', '伴唱', '重唱', '切歌', '音量', '音量', '降调', '升调', '音效', '已点'])

    buttons[8].click()
    await nextTick()
    expect(mixerOpened).toBe(true)
  })

  it('底部小屏按 Android TV 比例随视口等比放大且严格维持 16:9 约束', () => {
    expect(bottomDockSource).toContain('--ktv-dock-height, clamp(140px, 16vh, 176px)')
    expect(bottomDockSource).toContain('aspect-ratio: 16 / 9')
    expect(bottomDockSource).toContain('min(calc(var(--dock-h) * 16 / 9), 26vw, 356px)')
    expect(bottomDockSource).toContain('width: min(192px, 56vw)')
  })

  it('底部控台指针点击切歌后不粘滞焦点，且 hover 仅在精确指针设备上生效', async () => {
    root = document.createElement('div')
    document.body.appendChild(root)
    app = createApp(KtvBottomDock)
    app.use(pinia)
    app.mount(root)
    await nextTick()

    const nextBtn = root.querySelector('button[aria-label="切歌"]')
    expect(nextBtn).toBeTruthy()
    nextBtn.focus()
    expect(document.activeElement).toBe(nextBtn)

    nextBtn.dispatchEvent(new Event('pointerdown', { bubbles: true }))
    nextBtn.dispatchEvent(new MouseEvent('click', { bubbles: true, detail: 1 }))
    await nextTick()
    expect(document.activeElement).not.toBe(nextBtn)

    expect(bottomDockSource).toContain('@media (hover: hover) and (pointer: fine)')
    expect(bottomDockSource).toMatch(/@media\s*\(hover:\s*hover\)\s*and\s*\(pointer:\s*fine\)[\s\S]*\.dock-circle:not\(:disabled\):hover\s+\.dock-icon-ring/)
  })
})
