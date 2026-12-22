/**
 * Browser stream selection and zero-disk-cache fallback resolution.
 * Uses native Range streaming for browser-compatible MP4/WebM/audio tracks,
 * and falls back to the backend FFmpeg pipe:1 stream for incompatible containers,
 * runtime decoder failures, or server-side DUAL_TRACK audio selection.
 */

const BROWSER_NATIVE_EXT_RE = /\.(mp4|m4v|webm|mp3|flac|m4a|wav|ogg)(?:$|\?)/i
const MKV_EXT_RE = /\.mkv(?:$|\?)/i
const AUDIO_EXT_RE = /\.(mp3|flac|m4a|wav|ogg)(?:$|\?)/i
const NATIVE_FORMAT_TOKENS = new Set(['mp4', 'm4v', 'mov', 'webm', 'mp3', 'flac', 'm4a', 'aac', 'ogg', 'wav'])
const NATIVE_VIDEO_CODECS = new Set(['h264', 'avc', 'avc1', 'h.264', 'vp8', 'vp9', 'av1', 'av01'])
const NATIVE_AUDIO_CODECS = new Set(['aac', 'mp4a', 'mp3', 'opus', 'vorbis', 'flac', 'pcm_s16le', 'pcm_s24le'])

function normalizeCodec(value) {
  const c = String(value || '').trim().toLowerCase()
  return c && c !== 'unknown' ? c : ''
}

export function resolveTargetAudioTrack(audioLayout, vocalMode) {
  if (!audioLayout || audioLayout.layout !== 'DUAL_TRACK') return null
  const wantsOriginal = vocalMode === 'original'
  const candidate = wantsOriginal ? audioLayout.originalTrackIndex : audioLayout.accompanimentTrackIndex
  return Number.isInteger(candidate) && candidate >= 0 ? candidate : null
}

function isAudioOnlyPlayback(playback, song) {
  if (song?.mediaType === 'AUDIO') return true
  const pathHint = playback?.streamUrl || ''
  return AUDIO_EXT_RE.test(pathHint)
}

export function isBrowserNativeFormat(playback, song) {
  if (!playback || playback.kind === 'LIVE_TRANSCODE') return false
  const audioOnly = isAudioOnlyPlayback(playback, song)
  const vCodec = normalizeCodec(playback.videoCodec || song?.videoCodec)
  const aCodec = normalizeCodec(playback.audioCodec || song?.audioCodec)
  if (!audioOnly && vCodec && !NATIVE_VIDEO_CODECS.has(vCodec)) return false
  if (aCodec && !NATIVE_AUDIO_CODECS.has(aCodec)) return false

  const fmt = String(playback.format || song?.format || '').trim().toLowerCase()
  const url = String(playback.streamUrl || '')
  const tokens = fmt ? fmt.split(/[\s,;/|]+/).filter(Boolean) : []
  if (tokens.includes('matroska') || tokens.includes('mkv') || MKV_EXT_RE.test(url)) {
    // Allow single-track MKV with known browser-compatible codecs to try native Range direct play;
    // browsers without MKV demux support (e.g. Safari) fall back to backend live transcode on error.
    return !audioOnly && playback.audioTracks === 1 && Boolean(vCodec) && Boolean(aCodec)
  }
  if (tokens.some(token => NATIVE_FORMAT_TOKENS.has(token))) return true
  return BROWSER_NATIVE_EXT_RE.test(url)
}

/**
 * Computes the stream URL and transport behavior for the active browser `<video>`/`<audio>` element.
 */
export function buildWebStreamSpec({
  playback,
  audioLayout,
  vocalMode = 'accompaniment',
  startSeconds = 0,
  forceTranscode = false,
  softVideo = false,
  song = null,
  sid = '',
} = {}) {
  if (!playback || playback.status !== 'READY' || !playback.sourceFileId) {
    return { url: '', liveTranscode: false, trackSwitchedByServer: false, isAudioOnly: false }
  }

  const fileId = playback.sourceFileId
  const audioOnly = isAudioOnlyPlayback(playback, song)
  const isDualTrack = !audioOnly && audioLayout?.layout === 'DUAL_TRACK' && (playback.audioTracks == null || playback.audioTracks >= 2)
  const needsLiveTranscode = Boolean(forceTranscode)
    || Boolean(softVideo)
    || playback.kind === 'LIVE_TRANSCODE'
    || (!audioOnly && !isBrowserNativeFormat(playback, song))
    || isDualTrack

  if (!needsLiveTranscode) {
    return {
      url: `/api/stream/${fileId}`,
      liveTranscode: false,
      trackSwitchedByServer: false,
      isAudioOnly: audioOnly,
    }
  }

  const params = new URLSearchParams()
  params.set('transcode', 'true')
  if (isDualTrack) {
    params.set('mergeTracks', 'true')
  }
  if (softVideo) {
    params.set('softVideo', 'true')
  }
  const normalizedSid = String(sid || '').trim()
  if (normalizedSid) {
    params.set('sid', normalizedSid)
  }
  const clampedStart = Number.isFinite(startSeconds) && startSeconds > 0.5 ? startSeconds : 0
  if (clampedStart > 0) params.set('start', clampedStart.toFixed(3))

  return {
    url: `/api/stream/${fileId}?${params.toString()}`,
    liveTranscode: true,
    trackSwitchedByServer: isDualTrack,
    isAudioOnly: audioOnly,
  }
}
