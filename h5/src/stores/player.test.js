// @vitest-environment jsdom

import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import { usePlayerStore } from './player'

class SocketStub {
  static OPEN = 1
  static instances = []

  constructor(url) {
    this.url = url
    this.readyState = 0
    this.close = vi.fn()
    SocketStub.instances.push(this)
  }
}

describe('usePlayerStore', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    SocketStub.instances = []
  })

  afterEach(() => vi.unstubAllGlobals())

  const snapshot = {
    playing: { queueId: 1, song: { id: 10, title: '晴天', durationMs: 269000 }, orderedByNick: '小明' },
    list: [
      { queueId: 2, song: { id: 11, title: '七里香' }, orderedByNick: '小红', status: 'waiting' }
    ],
    state: 'playing', volume: 70, muted: false, vocalMode: 'accompaniment',
    audioLayout: {
      layout: 'DUAL_CHANNEL', originalTrackIndex: null, accompanimentTrackIndex: null,
      originalChannel: 'LEFT', accompanimentChannel: 'RIGHT'
    }
  }

  it('sync_full 应用快照', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', snapshot)
    expect(p.state).toBe('playing')
    expect(p.volume).toBe(70)
    expect(p.nowPlaying.song.title).toBe('晴天')
    expect(p.queue).toHaveLength(1)
    expect(p.queueCount).toBe(1)
    expect(p.audioLayout.layout).toBe('DUAL_CHANNEL')
  })

  it('mirrors playback preparation status from the server snapshot', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', {
      ...snapshot,
      playback: { kind: 'TRANSCODE', status: 'PREPARING', sourceFileId: 7, variantId: 88 }
    })

    expect(p.playback.status).toBe('PREPARING')
    expect(p.playback.variantId).toBe(88)

    p.handleEvent('player_state', { ...snapshot, playback: { kind: 'TRANSCODE', status: 'READY', streamUrl: '/api/playback/stream/88' } })
    expect(p.playback.status).toBe('READY')
  })

  it('keeps a live-transcode resolver descriptor as protocol data without changing the queue projection', () => {
    const p = usePlayerStore()
    const livePipe = {
      kind: 'LIVE_TRANSCODE',
      status: 'READY',
      sourceFileId: 7,
      variantId: null,
      streamUrl: '/api/stream/7?transcode=true',
      audioTracks: 2
    }

    p.handleEvent('sync_full', { ...snapshot, playback: livePipe })

    expect(p.playback).toEqual(livePipe)
    expect(p.nowPlaying.song.id).toBe(10)
    expect(p.positionMs).toBe(0)
    expect(p.state).toBe('playing')
  })
  it('queue_updated 刷新队列', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', snapshot)
    p.handleEvent('queue_updated', { ...snapshot, list: [] })
    expect(p.queue).toHaveLength(0)
  })

  it('progress 更新播放位置', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', snapshot)
    p.handleEvent('progress', { position_ms: 42000 })
    expect(p.positionMs).toBe(42000)
  })

  it('ignores a delayed progress event from the previous queue item', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', {
      ...snapshot,
      playing: { ...snapshot.playing, queueId: 22 },
      positionMs: 1000,
      stateRevision: 22
    })

    p.handleEvent('progress', { queue_id: 21, position_ms: 92000 })

    expect(p.nowPlaying.queueId).toBe(22)
    expect(p.stateRevision).toBe(22)
    expect(p.positionMs).toBe(1000)
  })

  it('accepts progress for the active queue and preserves legacy events without queue identity', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', {
      ...snapshot,
      playing: { ...snapshot.playing, queueId: 22 },
      positionMs: 1000
    })

    p.handleEvent('progress', { queue_id: 22, position_ms: 2500 })
    expect(p.positionMs).toBe(2500)

    p.handleEvent('progress', { position_ms: 3000 })
    expect(p.positionMs).toBe(3000)
  })

  it('does not apply a late unscoped progress event after the queue becomes idle', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', { ...snapshot, playing: null, positionMs: 0 })

    p.handleEvent('progress', { position_ms: 92000 })

    expect(p.nowPlaying).toBeNull()
    expect(p.positionMs).toBe(0)
  })

  it('playback_seeked 使用服务端快照位置', () => {
    const p = usePlayerStore()
    p.handleEvent('playback_seeked', { ...snapshot, positionMs: 12345 })
    expect(p.positionMs).toBe(12345)
  })

  it('effect_play 记录音效', () => {
    const p = usePlayerStore()
    p.handleEvent('effect_play', { effect_id: 'clap' })
    expect(p.lastEffect).toBe('clap')
  })

  it('history_updated increments the history revision', () => {
    const p = usePlayerStore()
    expect(p.historyRevision).toBe(0)

    p.handleEvent('history_updated', { queue_id: 42 })

    expect(p.historyRevision).toBe(1)
  })

  it('toast updates lastToast for non-blank text and increments sequence', () => {
    const p = usePlayerStore()
    p.handleEvent('toast', { text: '当前歌曲播放失败，已自动切换下一首' })
    const first = p.lastToast
    expect(first.text).toBe('当前歌曲播放失败，已自动切换下一首')

    p.handleEvent('toast', { text: '当前歌曲播放失败，已自动切换下一首' })
    expect(p.lastToast.id).toBeGreaterThan(first.id)
    p.handleEvent('toast', { text: '   ' })
    expect(p.lastToast.id).toBe(first.id + 1)
  })

  it('connects once and safely disconnects an absent or active socket', () => {
    vi.stubGlobal('WebSocket', SocketStub)
    const p = usePlayerStore()
    p.disconnect()
    p.connect()
    const socket = p.socket
    p.connect()

    expect(SocketStub.instances).toHaveLength(1)
    expect(p.socket).toBe(socket)
    p.disconnect()
    expect(socket.closed).toBe(true)
    expect(p.socket).toBeNull()
    p.disconnect()
  })

  it('ignores progress events without a numeric position and defaults missing effect ids', () => {
    const p = usePlayerStore()
    p.positionMs = 123
    p.handleEvent('progress', null)
    p.handleEvent('progress', { position_ms: '456' })
    expect(p.positionMs).toBe(123)

    p.handleEvent('effect_play', {})
    expect(p.lastEffect).toBeNull()
    p.handleEvent('unknown-event', {})
    expect(p.positionMs).toBe(123)
  })

  it('无播放时 nowPlaying 为 null', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', { ...snapshot, playing: null })
    expect(p.nowPlaying).toBeNull()
  })

  it('uses the server-reported TV status and keeps it unknown before the first status', () => {
    const p = usePlayerStore()
    expect(p.tvOnline).toBeNull()
    p.handleEvent('sync_full', { ...snapshot, tvOnline: false })
    expect(p.tvOnline).toBe(false)
    p.handleEvent('sync_full', { ...snapshot })
    expect(p.tvOnline).toBe(false)
  })

  it('keeps newer playback state when an older control response arrives after the websocket snapshot', () => {
    const p = usePlayerStore()
    const newer = { ...snapshot, state: 'paused', volume: 90, stateRevision: 20 }
    const stale = {
      ...snapshot,
      playing: null,
      list: [],
      state: 'idle',
      volume: 10,
      stateRevision: 19
    }
    p.handleEvent('queue_updated', newer)

    p.applyControlResponse(stale)

    expect(p.stateRevision).toBe(20)
    expect(p.state).toBe('paused')
    expect(p.volume).toBe(90)
    expect(p.nowPlaying.queueId).toBe(snapshot.playing.queueId)
    expect(p.queue).toEqual(snapshot.list)
  })

  it('rejects legacy snapshots after the first revisioned snapshot', () => {
    const p = usePlayerStore()
    p.handleEvent('sync_full', { ...snapshot, stateRevision: 20, list: [] })

    p.applySnapshot({ ...snapshot, list: snapshot.list })

    expect(p.stateRevision).toBe(20)
    expect(p.queue).toEqual([])
  })

  it('ignores empty and unsafe snapshots after revisioned state', () => {
    const p = usePlayerStore()
    expect(p.applySnapshot(null)).toBeUndefined()

    p.handleEvent('sync_full', {
      ...snapshot,
      stateRevision: 10,
      positionMs: 500,
      volume: 42,
      muted: true,
      vocalMode: 'original',
      tvOnline: true,
      connectedPhones: 2,
      playback: { kind: 'FILE', status: 'READY' }
    })
    const previous = {
      positionMs: p.positionMs,
      volume: p.volume,
      muted: p.muted,
      vocalMode: p.vocalMode,
      tvOnline: p.tvOnline,
      connectedPhones: p.connectedPhones,
      playback: p.playback
    }

    expect(p.applySnapshot({ ...snapshot, stateRevision: 10.5 })).toBe(false)
    expect(p.applySnapshot({ ...snapshot, stateRevision: 9 })).toBe(false)
    expect(p.applySnapshot({ ...snapshot, stateRevision: 0 })).toBe(false)
    expect(p.$state).toMatchObject(previous)
    expect(p.stateRevision).toBe(10)
  })

  it('applies compatibility defaults and preserves optional values for partial snapshots', () => {
    const p = usePlayerStore()
    p.positionMs = 321
    p.volume = 44
    p.vocalMode = 'original'
    p.audioLayout = { layout: 'DUAL_TRACK' }
    p.tvOnline = true

    expect(p.applySnapshot({})).toBe(true)

    expect(p.nowPlaying).toBeNull()
    expect(p.state).toBe('idle')
    expect(p.positionMs).toBe(321)
    expect(p.volume).toBe(44)
    expect(p.muted).toBe(false)
    expect(p.vocalMode).toBe('original')
    expect(p.audioLayout).toEqual({ layout: 'DUAL_TRACK' })
    expect(p.queue).toEqual([])
    expect(p.tvOnline).toBe(true)
    expect(p.connectedPhones).toBe(0)
    expect(p.playback).toEqual({ kind: 'NONE', status: 'IDLE' })
  })

  it('accepts direct control snapshots and ignores invalid response shapes', () => {
    const p = usePlayerStore()
    p.applyControlResponse({ ...snapshot, stateRevision: 2, list: [] })
    expect(p.stateRevision).toBe(2)
    expect(p.queue).toEqual([])

    p.applyControlResponse({ list: 'not-an-array', state: 'playing' })
    p.applyControlResponse(null)
    expect(p.state).toBe('playing')
    expect(p.queue).toEqual([])
  })

  it('ignores an out-of-order room host event', () => {
    const p = usePlayerStore()
    p.handleEvent('room_host_changed', { claimed: true, hostUserId: 9, revision: 3 })
    p.handleEvent('room_host_changed', { claimed: false, hostUserId: null, revision: 2 })
    expect(p.roomHost.claimed).toBe(true)
    expect(p.roomHost.hostUserId).toBe(9)
    expect(p.roomHost.revision).toBe(3)
  })

  it('does not let a legacy host event overwrite a revisioned state', () => {
    const p = usePlayerStore()
    p.handleEvent('room_host_changed', { claimed: true, hostUserId: 9, revision: 3 })
    p.handleEvent('room_host_changed', { claimed: false, hostUserId: null })
    expect(p.roomHost.claimed).toBe(true)
    expect(p.roomHost.hostUserId).toBe(9)
    expect(p.roomHost.revision).toBe(3)
  })

  it('ignores non-object room-host events and accepts an unrevisioned first event only at revision zero', () => {
    const p = usePlayerStore()
    p.handleEvent('room_host_changed', null)
    p.handleEvent('room_host_changed', 'invalid')
    expect(p.roomHost.revision).toBe(0)

    p.handleEvent('room_host_changed', { claimed: true, hostUserId: 7, revision: 'invalid' })
    expect(p.roomHost.claimed).toBe(true)
    expect(p.roomHost.revision).toBe(0)

    p.handleEvent('room_host_changed', { claimed: true, hostUserId: 7, revision: 1 })
    p.handleEvent('room_host_changed', { claimed: false, hostUserId: null, revision: 'invalid' })
    expect(p.roomHost.claimed).toBe(true)
    expect(p.roomHost.revision).toBe(1)
  })

  it('derives isHost locally based on userStore serverUserId', () => {
    const p = usePlayerStore()
    const { useUserStore } = require('./user')
    const u = useUserStore()
    u.serverUserId = 8

    p.handleEvent('room_host_changed', { claimed: true, hostUserId: 7, isHost: true, revision: 4 })
    expect(p.roomHost.isHost).toBe(false)

    u.serverUserId = 7
    p.handleEvent('room_host_changed', { claimed: true, hostUserId: 7, isHost: false, revision: 5 })
    expect(p.roomHost.isHost).toBe(true)
  })

  it('switches cleanly between TV_CONSOLE, WEB_HOST, and WEB_REMOTE modes', () => {
    const p = usePlayerStore()
    p.socket = { send: vi.fn(), close: vi.fn() }
    p.connected = true

    p.handleEvent('sync_full', { ...snapshot, tvOnline: false, stateRevision: 10 })
    expect(p.effectiveMode).toBe('WEB_REMOTE')
    expect(p.socket.send).toHaveBeenCalledWith({
      type: 'web_player_claim',
      payload: { force: false }
    })

    p.handleEvent('player_role', { role: 'ACTIVE', generation: 4, lease_ms: 45000 })
    expect(p.isWebHost).toBe(true)
    expect(p.effectiveMode).toBe('WEB_HOST')

    p.reportProgress(1, 25000)
    expect(p.socket.send).toHaveBeenLastCalledWith({
      type: 'progress',
      payload: { queue_id: 1, position_ms: 25000, generation: 4, seek_sequence: 0 }
    })

    p.handleEvent('player_state', { ...snapshot, tvOnline: true, stateRevision: 11 })
    expect(p.isTvConsole).toBe(true)
    expect(p.effectiveMode).toBe('TV_CONSOLE')
    expect(p.webPlayerRole).toBe('STANDBY')
    expect(p.webPlayerGeneration).toBe(0)

    p.socket.send.mockClear()
    p.reportFinished(1)
    expect(p.socket.send).not.toHaveBeenCalled()
  })

  it('resets manual host modeOverride when server demotes web host to STANDBY', () => {
    const p = usePlayerStore()
    p.socket = { send: vi.fn(), close: vi.fn() }
    p.connected = true
    p.handleEvent('sync_full', { ...snapshot, tvOnline: false, stateRevision: 10 })

    p.setModeOverride('host')
    expect(p.modeOverride).toBe('host')

    p.handleEvent('player_role', { role: 'STANDBY', generation: 0, lease_ms: 45000 })
    expect(p.webPlayerRole).toBe('STANDBY')
    expect(p.modeOverride).toBe('auto')

    p.setModeOverride('host')
    expect(p.modeOverride).toBe('host')
    p.handleEvent('player_state', { ...snapshot, tvOnline: true, stateRevision: 11 })
    expect(p.modeOverride).toBe('auto')
  })

  it('wires socket connect callbacks, host registration lifecycle, and error/status edge branches', () => {
    vi.stubGlobal('WebSocket', SocketStub)
    const p = usePlayerStore()
    const { useUserStore } = require('./user')
    const u = useUserStore()
    u.clientToken = 'tok-1'

    p.connect()
    const socket = p.socket
    expect(socket.getClientToken()).toBe('tok-1')
    u.clientToken = ''
    expect(socket.getClientToken()).toBe('')
    expect(socket.getPingPayload()).toBeNull()

    socket.send = vi.fn()
    socket.onStatus(true)
    expect(p.connected).toBe(true)

    p.tvOnline = false
    p.modeOverride = 'console'
    p.syncWebPlayerRegistration()
    expect(socket.send).toHaveBeenCalledWith({ type: 'web_player_release' })

    socket.send.mockClear()
    p.modeOverride = 'auto'
    p.webPlayerRole = 'ACTIVE'
    p.webPlayerGeneration = 5
    expect(socket.getPingPayload()).toEqual({ generation: 5 })
    p.syncWebPlayerRegistration()
    expect(socket.send).not.toHaveBeenCalled()

    p.tvOnline = true
    p.syncWebPlayerRegistration()
    expect(socket.send).toHaveBeenCalledWith({ type: 'web_player_release' })
    socket.send.mockClear()
    p.syncWebPlayerRegistration()
    expect(socket.send).not.toHaveBeenCalled()

    p.setModeOverride('invalid-mode')
    p.setModeOverride('host')
    expect(p.modeOverride).toBe('auto')
    p.claimWebPlayer(false)
    expect(socket.send).not.toHaveBeenCalled()
    p.claimWebPlayer(true)
    expect(socket.send).toHaveBeenCalledWith({ type: 'web_player_claim', payload: { force: true } })

    p.handleEvent('player_role', null)
    p.handleEvent('player_role', { role: 'ACTIVE', generation: 'bad' })
    expect(p.webPlayerRole).toBe('STANDBY')
    expect(p.webPlayerGeneration).toBe(0)
    p.tvOnline = false
    p.handleEvent('player_role', { role: 'ACTIVE', generation: 'bad' })
    expect(p.webPlayerRole).toBe('ACTIVE')
    expect(p.webPlayerGeneration).toBe(0)

    p.handleEvent('web_player_state', null)
    p.handleEvent('web_player_state', { active: true, holderToken: 'tok-holder' })
    expect(p.webPlayerActive).toBe(true)
    expect(p.webPlayerHolderToken).toBe('tok-holder')
    p.handleEvent('web_player_state', { active: false })
    expect(p.webPlayerHolderToken).toBeNull()

    socket.send.mockClear()
    p.reportProgress(1, 5000)
    p.reportPlayError(9, 1, 'bad')
    expect(socket.send).not.toHaveBeenCalled()

    p.webPlayerGeneration = 7
    p.reportProgress(0, 5000)
    p.reportFinished(0)
    p.reportPlayError(9, 0, 'bad')
    expect(socket.send).not.toHaveBeenCalled()

    p.reportProgress(2, 'bad')
    expect(socket.send).toHaveBeenLastCalledWith({
      type: 'progress',
      payload: { queue_id: 2, position_ms: 0, generation: 7, seek_sequence: 0 }
    })
    p.reportFinished(2)
    expect(socket.send).toHaveBeenLastCalledWith({
      type: 'finished',
      payload: { queue_id: 2, generation: 7 }
    })
    p.reportPlayError(9, 2, '解码失败')
    expect(socket.send).toHaveBeenLastCalledWith({
      type: 'play_error',
      payload: { file_id: 9, queue_id: 2, message: '解码失败', generation: 7 }
    })
    p.reportPlayError(null, 2, '')
    expect(socket.send).toHaveBeenLastCalledWith({
      type: 'play_error',
      payload: { queue_id: 2, message: '媒体播放失败', generation: 7 }
    })

    socket.onEvent('history_updated', {})
    expect(p.historyRevision).toBe(1)

    socket.onStatus(false)
    expect(p.connected).toBe(false)
    expect(p.webPlayerRole).toBe('STANDBY')
    expect(p.webPlayerGeneration).toBe(0)
    p.syncWebPlayerRegistration()
  })

  it('covers socket connect clientToken catch fallback when Pinia is deactivated', () => {
    vi.stubGlobal('WebSocket', SocketStub)
    const p = usePlayerStore()
    p.connect()
    setActivePinia(undefined)
    expect(p.socket.getClientToken()).toBe('')
  })

  it('requeues unacknowledged finished reports on disconnect and clears on playback_report_ack', () => {
    vi.stubGlobal('WebSocket', SocketStub)
    const p = usePlayerStore()
    p.connect()
    const socket = p.socket
    socket.onStatus(true)
    p.tvOnline = false
    p.handleEvent('player_role', { role: 'ACTIVE', generation: 3 })
    socket.send = vi.fn(() => true)

    expect(p.reportFinished(55)).toBe(true)
    expect(socket.inFlightReports).toHaveLength(1)

    // Disconnecting before ACK promotes in-flight report back to pendingReports
    socket.onStatus(false)
    expect(socket.inFlightReports).toHaveLength(0)
    expect(socket.pendingReportCount).toBe(1)

    // Reconnecting as WEB_HOST replays with new generation; ACK clears it
    socket.onStatus(true)
    p.handleEvent('player_role', { role: 'ACTIVE', generation: 4 })
    expect(socket.send).toHaveBeenLastCalledWith({
      type: 'finished',
      payload: { queue_id: 55, generation: 4 },
    })
    p.handleEvent('playback_report_ack', { report_type: 'finished', queue_id: 55, status: 'APPLIED' })
    expect(socket.inFlightReports).toHaveLength(0)
    expect(socket.pendingReportCount).toBe(0)
  })

  it('keeps WEB_HOST unmuted during transient WebSocket reconnect until server assigns STANDBY or TV online', () => {
    vi.stubGlobal('WebSocket', SocketStub)
    const p = usePlayerStore()
    p.connect()
    const socket = p.socket
    socket.onStatus(true)
    p.tvOnline = false
    p.webPlayerActive = true
    p.handleEvent('player_role', { role: 'ACTIVE', generation: 2 })
    expect(p.isSilentConsole).toBe(false)

    // Brief WS drop sets webPlayerRole=STANDBY temporarily, but keeps isSilentConsole=false
    socket.onStatus(false)
    expect(p.wasWebHostBeforeDisconnect).toBe(true)
    expect(p.isSilentConsole).toBe(false)

    // Reconnect before role response still preserves audio; demotion to STANDBY mutes immediately
    socket.onStatus(true)
    expect(p.isSilentConsole).toBe(false)

    p.handleEvent('player_role', { role: 'STANDBY', generation: 0 })
    expect(p.wasWebHostBeforeDisconnect).toBe(false)
    expect(p.isSilentConsole).toBe(true)
  })

  it('handles console override, seek_sequence progress ordering, non-object songs, pitch bounds, and play_error tracking', () => {
    vi.stubGlobal('WebSocket', SocketStub)
    const p = usePlayerStore()
    p.tvOnline = false
    p.modeOverride = 'console'
    expect(p.isSilentConsole).toBe(true)
    p.modeOverride = 'auto'

    // applySnapshot with non-object playing.song and queue item.song
    p.applySnapshot({
      stateRevision: 10,
      state: 'playing',
      seekSequence: 5,
      playing: { queueId: 77, song: null, orderedByNick: 'A' },
      list: [{ queueId: 78, song: null }],
    })
    expect(p.nowPlaying.song).toBeNull()
    expect(p.queue[0].song).toBeNull()

    // Older seek_sequence progress is ignored; equal/newer seek_sequence updates both fields
    p.handleEvent('progress', { queue_id: 77, position_ms: 1000, seek_sequence: 4 })
    expect(p.positionMs).toBe(0)
    expect(p.seekSequence).toBe(5)
    p.handleEvent('progress', { queue_id: 77, position_ms: 3500, seek_sequence: 6 })
    expect(p.positionMs).toBe(3500)
    expect(p.seekSequence).toBe(6)

    // Pitch clamping and non-numeric guards
    p.setPitch('bad')
    expect(p.pitchSemitones).toBe(0)
    p.adjustPitch(3)
    expect(p.pitchSemitones).toBe(3)
    p.adjustPitch('invalid')
    expect(p.pitchSemitones).toBe(3)
    p.setPitch(9)
    expect(p.pitchSemitones).toBe(6)
    p.setPitch(-9)
    expect(p.pitchSemitones).toBe(-6)

    // replayPendingReports returns 0 when not active host
    expect(p.replayPendingReports()).toBe(0)

    // reportProgress defaults null seekSequence to 0; reportPlayError tracks in-flight when sent
    p.connect()
    const socket = p.socket
    socket.onStatus(true)
    p.handleEvent('player_role', { role: 'ACTIVE', generation: 9 })
    socket.send = vi.fn(() => true)
    p.seekSequence = null
    p.reportProgress(77, 1200)
    expect(socket.send).toHaveBeenLastCalledWith({
      type: 'progress',
      payload: { queue_id: 77, position_ms: 1200, generation: 9, seek_sequence: 0 },
    })

    expect(p.reportPlayError(11, 77, 'codec error')).toBe(true)
    expect(socket.inFlightReports).toEqual([
      { kind: 'play_error', queueId: 77, fileId: 11, message: 'codec error' },
    ])
  })

  it('auto-reclaims non-forcibly on LEASE_EXPIRED standby while staying unmuted and keeping pending reports', () => {
    vi.stubGlobal('WebSocket', SocketStub)
    const p = usePlayerStore()
    p.connect()
    const socket = p.socket
    socket.onStatus(true)
    socket.send = vi.fn(() => true)
    socket.clearPendingReports = vi.fn()
    p.tvOnline = false
    p.modeOverride = 'host'
    p.webPlayerActive = true
    p.handleEvent('player_role', { role: 'ACTIVE', generation: 2 })
    socket.send.mockClear()

    p.handleEvent('player_role', { role: 'STANDBY', generation: 0, lease_ms: 90000, reason: 'LEASE_EXPIRED' })

    expect(p.wasWebHostBeforeDisconnect).toBe(true)
    expect(p.isSilentConsole).toBe(false)
    expect(p.modeOverride).toBe('host')
    expect(socket.clearPendingReports).not.toHaveBeenCalled()
    expect(socket.send).toHaveBeenCalledWith({
      type: 'web_player_claim',
      payload: { force: false },
    })

    // 非租约失效的 STANDBY（如被其他端接管）不自动抢回，并清理临时态
    socket.send.mockClear()
    p.handleEvent('player_role', { role: 'STANDBY', generation: 0, lease_ms: 90000 })
    expect(p.wasWebHostBeforeDisconnect).toBe(false)
    expect(p.modeOverride).toBe('auto')
    expect(socket.clearPendingReports).toHaveBeenCalledTimes(1)
    expect(socket.send).not.toHaveBeenCalled()

    // 手动控制台模式或 TV 在线时不自动抢回
    p.modeOverride = 'console'
    p.handleEvent('player_role', { role: 'STANDBY', generation: 0, lease_ms: 90000, reason: 'LEASE_EXPIRED' })
    expect(socket.send).not.toHaveBeenCalled()
  })
})
