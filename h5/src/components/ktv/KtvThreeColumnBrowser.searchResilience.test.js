// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import { createPinia, setActivePinia } from 'pinia'

const { apiMock } = vi.hoisted(() => ({
  apiMock: {
    searchSongs: vi.fn(async () => []),
    browseSongPage: vi.fn(async () => ({ items: [{ id: 1, title: '热门歌', artist: '歌手A', mediaType: 'KTV_VIDEO' }], total: 1 })),
    ranking: vi.fn(async () => []),
    newSongs: vi.fn(async () => []),
    artists: vi.fn(async () => []),
    artistsPage: vi.fn(async () => ({ items: [], total: 0 })),
    browseArtistPage: vi.fn(async () => ({ items: [], total: 0 })),
    browseArtistInitials: vi.fn(async () => []),
    tags: vi.fn(async () => []),
    languages: vi.fn(async () => []),
    favoriteIds: vi.fn(async () => []),
    favorites: vi.fn(async () => [])
  }
}))

vi.mock('../../api/client', () => ({
  default: apiMock,
  makeControls: () => ({ orderSong: vi.fn() })
}))
vi.mock('../../composables/useToast', async () => {
  const { ref } = await import('vue')
  return { useToast: () => ({ message: ref(''), toast: vi.fn() }) }
})

import KtvThreeColumnBrowser from './KtvThreeColumnBrowser.vue'
import { useUserStore } from '../../stores/user'

async function flushPromises() {
  await Promise.resolve()
  await Promise.resolve()
  await nextTick()
}

describe('KtvThreeColumnBrowser 搜索韧性、非阻塞反馈与缓存', () => {
  let app
  let root
  let pinia

  beforeEach(() => {
    vi.useFakeTimers()
    localStorage.clear()
    pinia = createPinia()
    setActivePinia(pinia)
    const user = useUserStore()
    user.token = 'test-token'
    user.serverUserId = 1

    root = document.createElement('div')
    document.body.appendChild(root)
  })

  afterEach(() => {
    vi.useRealTimers()
    if (app) app.unmount()
    if (root?.parentNode) root.parentNode.removeChild(root)
    vi.clearAllMocks()
  })

  it('在已有列表时直接输入 YQXS 显示搜索中提示，失败时展示可点击重试条，再次命中走缓存', async () => {
    let rejectSearch
    apiMock.searchSongs.mockImplementationOnce(() => new Promise((_, reject) => {
      rejectSearch = reject
    }))

    app = createApp(KtvThreeColumnBrowser, { initialTab: 'song_name' })
    app.use(pinia)
    app.mount(root)
    await flushPromises()

    expect(root.querySelectorAll('.song-card').length).toBe(1)

    const input = root.querySelector('.kb-input-row input')
    input.value = 'YQXS'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()

    vi.advanceTimersByTime(150)
    await nextTick()

    // Non-blocking searching status is visible even when previous songs remain rendered
    expect(root.querySelector('.stage-inline-status')?.textContent).toContain('YQXS')
    expect(apiMock.searchSongs).toHaveBeenCalledWith('YQXS', '', 0, expect.objectContaining({ signal: expect.any(AbortSignal) }))

    // Simulate timeout / failure -> inline error banner must appear instead of silent freeze
    const timeoutErr = new Error('请求超时，请检查网络后重试')
    timeoutErr.code = 'TIMEOUT'
    rejectSearch(timeoutErr)
    await flushPromises()

    const errorBanner = root.querySelector('.stage-inline-error')
    expect(errorBanner).not.toBeNull()
    expect(errorBanner.textContent).toContain('请求超时')

    // Click Retry -> bypassCache and succeed
    apiMock.searchSongs.mockResolvedValueOnce([{ id: 99, title: '一曲相思', artist: '半阳', mediaType: 'KTV_VIDEO' }])
    errorBanner.querySelector('button').click()
    await flushPromises()

    expect(root.querySelector('.stage-inline-error')).toBeNull()
    expect(root.textContent).toContain('一曲相思')

    // Change keyword to YQ, then switch back to YQXS -> YQXS hits frontend cache (no 3rd searchSongs call for YQXS)
    apiMock.searchSongs.mockResolvedValueOnce([{ id: 100, title: '一起', artist: '歌手B', mediaType: 'KTV_VIDEO' }])
    input.value = 'YQ'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()
    vi.advanceTimersByTime(150)
    await flushPromises()
    expect(apiMock.searchSongs).toHaveBeenCalledTimes(3)

    input.value = 'YQXS'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()
    vi.advanceTimersByTime(150)
    await flushPromises()

    expect(apiMock.searchSongs).toHaveBeenCalledTimes(3)
    expect(root.textContent).toContain('一曲相思')
  })

  it('热歌新歌榜单模式下输入关键字仅做本地过滤，不重复拉取 ranking 接口', async () => {
    apiMock.ranking.mockResolvedValue([
      { id: 10, title: '一曲相思', artist: '半阳', titleInitials: 'yqxs', mediaType: 'KTV_VIDEO' },
      { id: 11, title: '晴天', artist: '周杰伦', titleInitials: 'qt', mediaType: 'KTV_VIDEO' }
    ])

    app = createApp(KtvThreeColumnBrowser, { initialTab: 'hot_new' })
    app.use(pinia)
    app.mount(root)
    await flushPromises()

    // Switch to 30天飙升榜
    const rankingBtn = [...root.querySelectorAll('.left-rail button')].find(b => b.textContent.includes('30天飙升榜'))
    rankingBtn.click()
    await flushPromises()
    expect(apiMock.ranking).toHaveBeenCalledTimes(1)

    const input = root.querySelector('.kb-input-row input')
    input.value = 'YQXS'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()
    vi.advanceTimersByTime(150)
    await flushPromises()

    expect(apiMock.ranking).toHaveBeenCalledTimes(1)
    expect(root.textContent).toContain('一曲相思')
    expect(root.textContent).not.toContain('晴天')
  })

  it('搜索 ZJL 进入周杰伦后清空搜索框，返回歌手列表恢复 ZJL，直接切其他分类Tab时丢弃暂存并清空', async () => {
    apiMock.browseArtistPage.mockImplementation(async (params) => {
      if (params?.keyword === 'ZJL') {
        return { items: [{ name: '周杰伦', artistKey: 'jay', songCount: 120 }], total: 1, regionDataAvailable: true }
      }
      return { items: [{ name: '全部歌手', artistKey: 'all', songCount: 10 }], total: 1, regionDataAvailable: true }
    })
    apiMock.browseSongPage.mockImplementation(async (params) => {
      if (params?.artist === '周杰伦' && params?.keyword === 'QT') {
        return { items: [{ id: 202, title: '晴天', artist: '周杰伦', mediaType: 'KTV_VIDEO' }], total: 1 }
      }
      if (params?.artist === '周杰伦') {
        return {
          items: [
            { id: 201, title: '七里香', artist: '周杰伦', mediaType: 'KTV_VIDEO' },
            { id: 202, title: '晴天', artist: '周杰伦', mediaType: 'KTV_VIDEO' },
          ],
          total: 2,
        }
      }
      return { items: [{ id: 1, title: '默认热门', artist: '热门歌手', mediaType: 'KTV_VIDEO' }], total: 1 }
    })

    app = createApp(KtvThreeColumnBrowser, { initialTab: 'singer' })
    app.use(pinia)
    app.mount(root)
    await flushPromises()

    const input = root.querySelector('.kb-input-row input')
    input.value = 'ZJL'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()
    vi.advanceTimersByTime(150)
    await flushPromises()

    expect(root.textContent).toContain('周杰伦')
    const jayCard = root.querySelector('.artist-card')
    jayCard.click()
    await flushPromises()

    // 进入歌手周杰伦后：搜索框必须清空，歌曲请求不能携带 keyword='ZJL'
    expect(input.value).toBe('')
    expect(apiMock.browseSongPage).toHaveBeenCalledWith(
      expect.objectContaining({ artist: '周杰伦', artistKey: 'jay' }),
      expect.anything()
    )
    const firstArtistSongCall = apiMock.browseSongPage.mock.calls.find(c => c[0]?.artist === '周杰伦')
    expect(firstArtistSongCall[0].keyword).toBeUndefined()
    expect(root.textContent).toContain('七里香')

    // 在周杰伦详情内继续输入 QT 搜歌
    input.value = 'QT'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()
    vi.advanceTimersByTime(150)
    await flushPromises()
    expect(root.textContent).toContain('晴天')
    expect(root.textContent).not.toContain('七里香')

    // 点击「← 返回歌手列表」：搜索框恢复 ZJL 并回到周杰伦所在搜索歌手页
    const backArtistsBtn = [...root.querySelectorAll('.left-rail button')].find(b => b.textContent.includes('返回歌手列表'))
    expect(backArtistsBtn).toBeTruthy()
    backArtistsBtn.click()
    await flushPromises()
    expect(input.value).toBe('ZJL')
    expect(root.querySelector('.artist-card')?.textContent).toContain('周杰伦')

    // 再次进入周杰伦并输入 QT，然后直接点击顶部「歌名」Tab：清空临时输入且不恢复 ZJL
    root.querySelector('.artist-card').click()
    await flushPromises()
    expect(input.value).toBe('')
    input.value = 'QT'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await nextTick()
    vi.advanceTimersByTime(150)
    await flushPromises()

    const songTabBtn = [...root.querySelectorAll('.capsule-tab')].find(b => b.textContent.trim() === '歌名点歌')
    songTabBtn.click()
    await flushPromises()
    expect(input.value).toBe('')
    expect(apiMock.searchSongs).not.toHaveBeenCalled()
  })
})
