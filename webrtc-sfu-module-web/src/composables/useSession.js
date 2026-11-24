import { reactive } from 'vue'
import { readDocumentFile } from '../doc/readDocument.js'
import { BackgroundBlurPipeline, VIRTUAL_BACKGROUNDS } from '../media/backgroundBlur.js'
import { SfuClient } from '../sdk/sfu-client.js'

const SETTINGS_KEY = 'mti-sfu-settings'
const PEER_KEY = 'mti-sfu-peer'

const QUALITY = {
  auto: { mode: 'auto' },
  forward: { mode: 'forward' },
  mid: { mode: 'transcode', maxBitrateKbps: 800, scaleResolutionDownBy: 1.5 },
  low: { mode: 'transcode', maxBitrateKbps: 300, scaleResolutionDownBy: 3 },
  tl0: { mode: 'forward', maxTemporalLayer: 0 }
}

function defaults() {
  return {
    name: '',
    room: 'demo',
    token: '',
    server: '',
    cameraId: '',
    micId: '',
    speakerId: '',
    maxBitrateKbps: 2500,
    camOn: true,
    micOn: true,
    /** @type {'off'|'blur'|'virtual'} */
    backgroundEffect: 'off',
    virtualBg: 'office',
    layout: 'grid'
  }
}

function loadSettings() {
  try {
    const raw = Object.assign(defaults(), JSON.parse(localStorage.getItem(SETTINGS_KEY) || '{}'))
    // Migrate older boolean flag.
    if (raw.backgroundBlur && raw.backgroundEffect === 'off') {
      raw.backgroundEffect = 'blur'
    }
    delete raw.backgroundBlur
    if (!VIRTUAL_BACKGROUNDS[raw.virtualBg]) {
      raw.virtualBg = 'office'
    }
    if (!['off', 'blur', 'virtual'].includes(raw.backgroundEffect)) {
      raw.backgroundEffect = 'off'
    }
    return raw
  }
  catch (e) {
    return defaults()
  }
}

export const session = reactive({
  settings: loadSettings(),
  client: null,
  joined: false,
  joining: false,
  status: '未连接',
  statusKind: '',
  roomId: '',
  peerId: '',
  /** Room host: creator by default; only the current host can transfer. Also used as cinema host. */
  hostPeerId: '',
  features: {},
  permissions: [],
  recording: false,
  peers: [],
  tiles: [],
  messages: [],
  devices: { cameras: [], mics: [], speakers: [] },
  camOn: false,
  micOn: false,
  screenOn: false,
  pinnedId: null,
  activeSpeaker: null,
  snapshot: '',
  statsText: '',
  error: '',
  recordingPeers: {},
  /** peerId → { sourceLang, targetLang, caption } for live speech translation */
  translation: {},
  /** Bumps when a peer's original mic should drop out of the audio bus. */
  playbackRev: 0,
  /** Hidden audio-only streams for translated speech (not shown as video tiles). */
  translationAudios: [],
  /**
   * Real-time 3D reconstruction. The GPU sidecar subscribes to one publisher and publishes the
   * rendered scene back as a normal video peer (metadata kind=reconstruction), so the UI only has
   * to track the session and pin that tile.
   */
  reconstruction: {
    enabled: false,
    active: false,
    starting: false,
    sessionId: '',
    targetPeerId: '',
    publisher: '',
    state: '',
    error: '',
    autoPin: true,
    points: 0,
    keyframes: 0,
    fpsIn: 0,
    fpsOut: 0,
    gpuMemMb: 0,
    latencyMs: 0
  },
  blurBusy: false,
  /** 影院模式：房主播片，成员默认关摄像头、共享语音；影院内不使用翻译 */
  cinema: {
    active: false,
    hostPeerId: '',
    /** @type {''|'file'|'stream'|'doc'} */
    playSource: '',
    /** True while the current programme is paused; resume continues from the same position when possible. */
    paused: false,
    movieUrl: '',
    movieName: '',
    ingestPeerId: '',
    moviePeerId: '',
    panelCollapsed: false,
    camWasOn: false,
    openedAt: 0,
    docName: '',
    docText: '',
    docIndex: 0,
    docLen: 0,
    docStatus: ''
  }
})

/** Device camera tracks (never stop when only toggling blur). */
let rawCamStream = null
/** Published / preview video (raw or blurred output). */
let camStream = null
let micStream = null
let screenStream = null
/** 本次共享是否顶替了摄像头（原来摄像头是开着的）。停共享时据此决定要不要把摄像头接回来。 */
let screenReplacedCamera = false
let previewStream = null
/** 影院本地文件：隐藏 video + captureStream 发布 */
let cinemaFileVideo = null
let cinemaFileStream = null
let cinemaFileObjectUrl = null
/** 影院阅读文档：合成语音按字符进度高亮，并发布给其他人听 */
let docToken = 0
let docTimer = null
let docAudioCtx = null
let docSources = []
let docSend = null
let blurPipeline = null
let statsTimer = null
let errorTimer = null
const tileById = new Map()

function persist() {
  localStorage.setItem(SETTINGS_KEY, JSON.stringify(session.settings))
}

export function reportError(e) {
  const message = (e && e.message) || String(e)
  session.error = message
  clearTimeout(errorTimer)
  errorTimer = setTimeout(() => {
    if (session.error === message) {
      session.error = ''
    }
  }, 4500)
}

export function dismissError() {
  session.error = ''
}

function wsUrl() {
  const raw = (session.settings.server || '').trim()
  if (!raw) {
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:'
    return proto + '//' + location.host + '/ws'
  }
  let base = raw
  if (!/^wss?:\/\//i.test(base) && !/^https?:\/\//i.test(base)) {
    base = 'http://' + base
  }
  if (/^wss?:\/\//i.test(base)) {
    base = base.replace(/\/$/, '')
    return base.endsWith('/ws') ? base : base + '/ws'
  }
  return base.replace(/^http/i, 'ws').replace(/\/$/, '') + '/ws'
}

export function can(permission) {
  return session.permissions.includes('admin') || session.permissions.includes(permission)
}

export function peerName(peerId) {
  if (peerId === session.peerId) {
    return session.settings.name || '我'
  }
  const peer = session.peers.find(p => p.peerId === peerId)
  return (peer && peer.name) || peerId || ''
}

function videoConstraints() {
  const video = { width: { ideal: 1280 }, height: { ideal: 720 }, frameRate: { ideal: 30 } }
  if (session.settings.cameraId) {
    video.deviceId = { exact: session.settings.cameraId }
  }
  return video
}

function audioConstraints() {
  const audio = { echoCancellation: true, noiseSuppression: true, autoGainControl: true }
  if (session.settings.micId) {
    audio.deviceId = { exact: session.settings.micId }
  }
  return audio
}

function stopStream(stream) {
  if (stream) {
    stream.getTracks().forEach(track => track.stop())
  }
}

export async function refreshDevices() {
  if (!navigator.mediaDevices || !navigator.mediaDevices.enumerateDevices) {
    return
  }
  const list = await navigator.mediaDevices.enumerateDevices()
  session.devices.cameras = list.filter(d => d.kind === 'videoinput')
  session.devices.mics = list.filter(d => d.kind === 'audioinput')
  session.devices.speakers = list.filter(d => d.kind === 'audiooutput')
}

/** Lobby preview. Stopped automatically once the call takes the tracks over, or when the lobby closes unused. */
export async function openPreview() {
  if (session.joined) {
    return
  }
  releasePreview()
  if (!session.settings.camOn && !session.settings.micOn) {
    return
  }
  try {
    if (session.settings.camOn) {
      rawCamStream = await navigator.mediaDevices.getUserMedia({ video: videoConstraints(), audio: false })
      await applyCameraOutput()
    }
    if (session.settings.micOn) {
      micStream = await navigator.mediaDevices.getUserMedia({ audio: audioConstraints(), video: false })
    }
    previewStream = previewStreamOf()
    session.camOn = !!(camStream && camStream.getVideoTracks().length)
    session.micOn = !!(micStream && micStream.getAudioTracks().length)
    await refreshDevices()
  }
  catch (e) {
    releasePreview()
    session.camOn = false
    session.micOn = false
    session.settings.camOn = false
    session.settings.micOn = false
    reportError(e)
  }
}

function releasePreview() {
  stopBlurPipeline()
  stopStream(rawCamStream)
  if (camStream && camStream !== rawCamStream) {
    stopStream(camStream)
  }
  stopStream(micStream)
  previewStream = null
  rawCamStream = null
  camStream = null
  micStream = null
}

export function previewStreamOf() {
  const tracks = []
  if (camStream) {
    tracks.push(...camStream.getVideoTracks())
  }
  if (micStream) {
    tracks.push(...micStream.getAudioTracks())
  }
  if (tracks.length) {
    return new MediaStream(tracks)
  }
  return previewStream
}

export function closeUnusedPreview() {
  if (!session.joined) {
    releasePreview()
    session.camOn = false
    session.micOn = false
  }
}

async function stopBlurPipeline() {
  if (blurPipeline) {
    await blurPipeline.stop()
    blurPipeline = null
  }
}

function refreshLocalCamTile() {
  const tile = tileById.get('local-cam')
  if (tile && camStream) {
    tile.stream = camStream
    tile.rev++
  }
}

/**
 * Build camStream from rawCamStream according to backgroundEffect.
 * When already publishing, replaceTrack so the SFU keeps the same transceiver.
 */
async function applyCameraOutput() {
  const rawTrack = rawCamStream && rawCamStream.getVideoTracks()[0]
  if (!rawTrack) {
    await stopBlurPipeline()
    camStream = null
    return
  }

  const prevOut = camStream && camStream.getVideoTracks()[0]
  const prevPipeline = blurPipeline
  let nextStream = null
  let nextPipeline = null
  const effect = session.settings.backgroundEffect

  if (effect === 'blur' || effect === 'virtual') {
    session.blurBusy = true
    try {
      // New pipeline instance so the previously published canvas track stays alive until replaceTrack.
      nextPipeline = new BackgroundBlurPipeline({
        mode: effect === 'virtual' ? 'virtual' : 'blur',
        virtualKey: session.settings.virtualBg || 'office',
        strength: 16,
        fps: 24
      })
      nextStream = await nextPipeline.start(rawTrack)
      blurPipeline = nextPipeline
    }
    catch (e) {
      console.warn('[bg-effect] start failed', e)
      if (nextPipeline) {
        await nextPipeline.stop()
      }
      blurPipeline = prevPipeline
      session.settings.backgroundEffect = 'off'
      persist()
      reportError(new Error('背景效果启动失败，已关闭（请确认 /mediapipe 资源可访问）'))
      nextStream = new MediaStream([rawTrack])
      nextPipeline = null
    }
    finally {
      session.blurBusy = false
    }
  }
  else {
    blurPipeline = null
    nextStream = new MediaStream([rawTrack])
  }

  const nextTrack = nextStream.getVideoTracks()[0]
  if (session.joined && session.client && prevOut && nextTrack && prevOut !== nextTrack) {
    try {
      await session.client.replaceTrack(prevOut, nextTrack)
    }
    catch (e) {
      reportError(e)
    }
  }

  if (prevPipeline && prevPipeline !== blurPipeline) {
    await prevPipeline.stop()
  }

  camStream = nextStream
  refreshLocalCamTile()
}

function refreshLabels() {
  for (const tile of session.tiles) {
    if (tile.local) {
      continue
    }
    const cinema = tile.tracks.some(t => t.source && String(t.source).startsWith('cinema'))
    const screen = tile.tracks.some(t => t.source && String(t.source).startsWith('screen'))
    if (cinema) {
      tile.label = (session.cinema.movieName || '电影') + ' · ' + peerName(tile.peerId)
    }
    else {
      tile.label = peerName(tile.peerId) + (screen ? ' 的屏幕' : '')
    }
  }
}

function ensureTile(id, fields) {
  let tile = tileById.get(id)
  if (!tile) {
    tile = Object.assign({
      streamId: id,
      stream: null,
      local: false,
      peerId: '',
      label: '',
      tracks: [],
      speaking: false,
      paused: false,
      quality: 'auto',
      stats: '',
      prev: null,
      /** True for the 3D sidecar's video tile: shows the 「3D」 badge and is pinned by default. */
      recon: false,
      /** True when inbound video stopped arriving: the element would keep the last frame. */
      stalled: false,
      stallTicks: 0,
      rev: 0
    }, fields)
    // Keep the reactive proxy: tiles are mutated through tileById (outside session.tiles), and
    // writing to the raw object never fires the rev/stalled watchers behind hasVideo.
    tile = reactive(tile)
    tileById.set(id, tile)
    if (tile.local) {
      session.tiles.unshift(tile)
    }
    else {
      session.tiles.push(tile)
    }
  }
  return tile
}

function removeTile(id) {
  if (!tileById.has(id)) {
    return
  }
  tileById.delete(id)
  session.tiles = session.tiles.filter(t => t.streamId !== id)
  if (session.pinnedId === id) {
    session.pinnedId = null
  }
}

/**
 * Drops one remote track straight from the 'trackUnpublished' notification, without waiting for the
 * subscriber renegotiation. The last track of a tile takes the tile with it, so the receiver sees the
 * empty stage instead of a frozen frame from a track nobody sends anymore.
 */
function dropRemoteTrack(peerId, trackId) {
  for (const tile of session.tiles.filter(t => !t.local && t.peerId === peerId)) {
    const next = tile.tracks.filter(t => t.trackId !== trackId)
    if (next.length === tile.tracks.length) {
      continue
    }
    tile.tracks = next
    if (!next.length) {
      removeTile(tile.streamId)
    }
    else {
      tile.rev++
    }
  }
}

/** Server-side mute (admin) stops the RTP feed: treat a muted video track as "no picture". */
function setRemoteTrackMuted(peerId, trackId, muted) {
  for (const tile of session.tiles) {
    if (tile.local || tile.peerId !== peerId) {
      continue
    }
    const info = tile.tracks.find(t => t.trackId === trackId)
    if (!info || !!info.muted === !!muted) {
      continue
    }
    info.muted = !!muted
    tile.rev++
  }
}

function note(text, system) {
  session.messages.push({ id: Date.now() + Math.random(), text, system, at: Date.now() })
  if (session.messages.length > 300) {
    session.messages.splice(0, session.messages.length - 300)
  }
}

// ---------------------------------------------------------------- 3D reconstruction

/** True for the sidecar's WHIP publisher (metadata kind=reconstruction, or the recon- id prefix). */
function isReconPeer(peerId) {
  if (!peerId) {
    return false
  }
  const recon = session.reconstruction
  if (recon.publisher && peerId === recon.publisher) {
    return true
  }
  const peer = session.peers.find(p => p.peerId === peerId)
  if (peer && peer.metadata && peer.metadata.kind === 'reconstruction') {
    return true
  }
  return String(peerId).startsWith('recon-')
}

function isReconTile(streamId) {
  const tile = session.tiles.find(t => t.streamId === streamId)
  return !!(tile && tile.recon)
}

const RECON_ACTIVE_STATES = ['starting', 'init', 'tracking', 'lost', 'relocalizing', 'new_submap']

/** Applies one 'reconstruction' notification (started / progress / stopped / error). */
function applyReconEvent(e) {
  if (!e || (e.roomId && session.roomId && e.roomId !== session.roomId)) {
    return
  }
  const recon = session.reconstruction
  if (e.sessionId) {
    recon.sessionId = e.sessionId
  }
  if (e.targetPeerId) {
    recon.targetPeerId = e.targetPeerId
  }
  if (e.publisher) {
    recon.publisher = e.publisher
  }
  if (typeof e.autoPin === 'boolean') {
    recon.autoPin = e.autoPin
  }
  for (const field of ['points', 'keyframes', 'fpsIn', 'fpsOut', 'gpuMemMb', 'latencyMs']) {
    if (typeof e[field] === 'number') {
      recon[field] = e[field]
    }
  }
  if (e.state) {
    recon.state = e.state
  }
  if (e.error) {
    recon.error = e.error
  }

  if (RECON_ACTIVE_STATES.includes(recon.state)) {
    recon.active = true
    recon.starting = recon.state === 'starting' || recon.state === 'init'
    if (recon.autoPin && recon.publisher) {
      const tile = session.tiles.find(t => !t.local && t.peerId === recon.publisher && t.recon)
      if (tile) {
        session.pinnedId = tile.streamId
      }
    }
    return
  }

  if (recon.state === 'stopped' || recon.state === 'error') {
    const wasPinned = session.pinnedId && isReconTile(session.pinnedId)
    recon.active = false
    recon.starting = false
    recon.publisher = ''
    recon.points = 0
    recon.keyframes = 0
    recon.fpsIn = 0
    recon.fpsOut = 0
    recon.gpuMemMb = 0
    recon.latencyMs = 0
    if (wasPinned) {
      session.pinnedId = null
    }
    note(recon.state === 'error' ? '3D 重建失败：' + (recon.error || '未知错误') : '3D 重建已停止', true)
    if (recon.state === 'stopped') {
      recon.sessionId = ''
    }
  }
}

async function refreshPeers() {
  if (!session.client) {
    return
  }
  try {
    const room = await session.client.getRoom()
    session.peers = room.peers || []
    if (room.hostPeerId !== undefined && room.hostPeerId !== null) {
      applyHostPeerId(room.hostPeerId)
    }
    if (room.activeSpeaker) {
      session.activeSpeaker = room.activeSpeaker
    }
    refreshLabels()
  }
  catch (e) {
    // The room is going away with the socket.
  }
}

function applyHostPeerId(hostPeerId) {
  const next = hostPeerId || ''
  session.hostPeerId = next
  if (session.cinema.active) {
    session.cinema.hostPeerId = next
  }
}

function bindClient(client) {
  client.on('track', info => {
    if (info.source === 'translation') {
      upsertTranslationAudio(info)
      return
    }
    if (session.translation[info.peerId] && info.track && info.track.kind === 'audio') {
      info.track.enabled = false
    }
    const tile = ensureTile(info.streamId, { peerId: info.peerId, stream: info.stream })
    tile.stream = info.stream
    tile.peerId = info.peerId
    if (!tile.tracks.some(t => t.trackId === info.trackId)) {
      tile.tracks.push(info)
    }
    tile.rev++
    refreshLabels()
    if (isReconPeer(info.peerId)) {
      tile.recon = true
      if (info.kind !== 'audio' && session.reconstruction.autoPin) {
        session.pinnedId = info.streamId
      }
    }
    if (session.cinema.active && info.kind === 'video') {
      const src = info.source ? String(info.source) : ''
      const isCinemaTrack = src.startsWith('cinema')
      const isIngestMovie = session.cinema.ingestPeerId && info.peerId === session.cinema.ingestPeerId
      const isHostFile = session.cinema.playSource === 'file'
        && session.cinema.moviePeerId
        && info.peerId === session.cinema.moviePeerId
        && isCinemaTrack
      if (isIngestMovie || isHostFile || isCinemaTrack) {
        session.pinnedId = info.streamId
      }
    }
  })
  client.on('trackRemoved', info => {
    if (info.source === 'translation') {
      session.translationAudios = session.translationAudios.filter(a => a.trackId !== info.trackId)
      return
    }
    const tile = tileById.get(info.streamId)
    if (!tile || tile.local) {
      return
    }
    tile.tracks = tile.tracks.filter(t => t.trackId !== info.trackId)
    if (!tile.tracks.length) {
      removeTile(info.streamId)
    }
  })
  client.on('peerJoined', p => {
    note((p.name || p.peerId) + ' 加入了房间', true)
    refreshPeers()
    if (session.cinema.active && isCinemaHost()) {
      broadcastCinemaState('sync').catch(() => {})
    }
  })
  client.on('peerLeft', p => {
    note(peerName(p.peerId) + ' 离开了' + (p.reason ? '（' + p.reason + '）' : ''), true)
    refreshPeers()
    if (session.cinema.active && p.peerId === cinemaHostPeerId()) {
      applyCinemaExit(false).catch(() => {})
      note('房主已离开，影院模式结束', true)
    }
  })
  client.on('hostChanged', h => {
    const wasHost = session.peerId && session.hostPeerId === session.peerId
    applyHostPeerId(h.hostPeerId)
    const nowHost = session.peerId && session.hostPeerId === session.peerId
    if (h.hostPeerId && !(wasHost && nowHost)) {
      note(nowHost
        ? '你已成为房主'
        : ('房主已交给 ' + peerName(h.hostPeerId)), true)
    }
    else if (!h.hostPeerId && wasHost) {
      note('房主席位空缺', true)
    }
    if (session.cinema.active) {
      if (!h.hostPeerId) {
        applyCinemaExit(true).catch(() => {})
        note('房主已离开，影院模式结束', true)
      }
      else if (wasHost && !nowHost) {
        stopCinemaPlaybackLocal().catch(() => {})
        applyAudienceCameraPolicy().catch(() => {})
        broadcastCinemaState('sync').catch(() => {})
      }
      else if (!wasHost && nowHost) {
        restoreAudienceCamera().catch(() => {})
      }
    }
  })
  client.on('trackPublished', () => refreshPeers())
  client.on('trackUnpublished', info => {
    dropRemoteTrack(info.peerId, info.trackId)
    refreshPeers()
  })
  client.on('trackMuted', info => {
    setRemoteTrackMuted(info.peerId, info.trackId, info.muted)
    refreshPeers()
  })
  client.on('activeSpeaker', s => {
    session.activeSpeaker = s.peerId
    for (const tile of session.tiles) {
      const screen = tile.tracks.some(t => t.source && String(t.source).startsWith('screen'))
      tile.speaking = !tile.local && !screen && tile.peerId === s.peerId
    }
  })
  client.on('message', m => {
    if (isCinemaPayload(m.data)) {
      handleCinemaMessage(m.from, m.data).catch(reportError)
      return
    }
    const text = typeof m.data === 'string' ? m.data : JSON.stringify(m.data)
    note(peerName(m.from) + '：' + text, false)
  })
  client.on('translation', m => {
    if (session.cinema.active) {
      return
    }
    const slot = session.translation[m.peerId]
    if (slot) {
      slot.caption = m.text || ''
      slot.sourceText = m.sourceText || ''
    }
  })
  client.on('reconstruction', e => applyReconEvent(e))
  client.on('qualityChanged', q => {
    note('画质调整 ' + (q.trackId || '') + ' → ' + q.mode + (q.congestion ? '（网络拥塞）' : ''), true)
  })
  client.on('recordingStarted', r => {
    note('开始录制 ' + (r.scope === 'room' ? '整个房间' : peerName(r.peerId)), true)
    if (r.scope === 'room') {
      session.recording = true
    }
    else if (r.peerId) {
      session.recordingPeers[r.peerId] = true
    }
  })
  client.on('recordingStopped', r => {
    note('停止录制 ' + (r.scope === 'room' ? '整个房间' : peerName(r.peerId)), true)
    if (r.scope === 'room') {
      session.recording = false
    }
    else if (r.peerId) {
      delete session.recordingPeers[r.peerId]
    }
  })
  client.on('motion', m => note('检测到运动：' + peerName(m.peerId) + '（' + Math.round(m.score) + '）', true))
  client.on('sipState', s => {
    note('SIP ' + s.number + '：' + s.state, true)
    refreshPeers()
  })
  client.on('connectionState', s => {
    const who = s.target === 'publisher' ? '发布' : '订阅'
    session.status = who + ' ' + s.state
    session.statusKind = s.state === 'connected' ? 'ok' : (s.state === 'failed' || s.state === 'disconnected' ? 'bad' : '')
  })
  client.on('disconnected', () => {
    session.status = '信令断开，正在重连…'
    session.statusKind = 'bad'
  })
  client.on('reconnected', () => {
    session.status = '已重连'
    session.statusKind = 'ok'
    refreshPeers()
  })
  client.on('kicked', k => {
    session.status = '被移出房间' + (k.reason ? '：' + k.reason : '')
    session.statusKind = 'bad'
    teardownMedia()
    session.joined = false
    session.client = null
  })
}

function startStats() {
  stopStats()
  statsTimer = setInterval(() => updateStats().catch(() => {}), 1000)
}

function stopStats() {
  if (statsTimer) {
    clearInterval(statsTimer)
    statsTimer = null
  }
}

async function updateStats() {
  const pc = session.client && session.client.subscriber
  if (!pc) {
    return
  }
  const report = await pc.getStats()
  const byMid = {}
  report.forEach(s => {
    if (s.type === 'inbound-rtp' && s.kind === 'video') {
      byMid[s.mid] = s
    }
  })
  for (const info of session.client.remoteTracks()) {
    const sample = byMid[info.mid]
    const tile = tileById.get(info.streamId)
    if (!sample || !tile) {
      continue
    }
    const prev = tile.prev || { bytes: sample.bytesReceived, ts: sample.timestamp }
    const deltaBytes = sample.bytesReceived - prev.bytes
    const kbps = Math.max(0, Math.round(deltaBytes * 8 / Math.max(1, sample.timestamp - prev.ts)))
    tile.prev = { bytes: sample.bytesReceived, ts: sample.timestamp }
    tile.stats = (sample.frameWidth || 0) + '×' + (sample.frameHeight || 0) + '  ' + Math.round(sample.framesPerSecond || 0) + ' fps  ' + kbps + ' kbps'
    trackLiveness(tile, deltaBytes)
  }
}

/** Samples of zero inbound bytes before a camera tile is considered dead (1 s each). */
const STALL_TICKS = 3

/**
 * A publisher that closes the camera (or dies mid-stream) leaves the receiver track "live" but silent,
 * and <video> keeps painting the last frame. Hide the picture until bytes flow again.
 * Screens/movies are skipped: a still image legitimately carries no new frames.
 */
function trackLiveness(tile, deltaBytes) {
  const source = ((tile.tracks || []).find(t => t.kind === 'video') || {}).source || ''
  const checkable = !source || String(source).startsWith('camera')
  const paused = tile.paused || (session.cinema.active && session.cinema.paused)
  const idle = checkable && !paused && deltaBytes <= 0
  tile.stallTicks = idle ? (tile.stallTicks || 0) + 1 : 0
  const stalled = tile.stallTicks >= STALL_TICKS
  if (tile.stalled !== stalled) {
    tile.stalled = stalled
    tile.rev++
  }
}

async function publishReadyTracks() {
  const client = session.client
  if (camStream && session.settings.camOn) {
    const tile = ensureTile('local-cam', { local: true, peerId: session.peerId, label: '我（摄像头）', stream: camStream })
    tile.stream = camStream
    tile.rev++
    await client.publish(camStream, {
      source: 'camera',
      maxBitrateKbps: Number(session.settings.maxBitrateKbps),
      contentHint: 'motion'
    })
    session.camOn = true
  }
  else {
    session.camOn = false
  }
  if (micStream && session.settings.micOn) {
    await client.publish(micStream, { source: 'mic' })
    session.micOn = true
  }
  else {
    session.micOn = false
  }
}

export async function join() {
  if (session.joining || session.joined) {
    return false
  }
  const room = (session.settings.room || '').trim()
  if (!room) {
    reportError(new Error('请填写房间号'))
    return false
  }
  const name = (session.settings.name || '').trim() || ('user-' + Math.random().toString(36).slice(2, 6))
  session.settings.name = name
  session.settings.room = room
  persist()
  session.joining = true
  session.error = ''
  try {
    if (!previewStream && (session.settings.camOn || session.settings.micOn)) {
      await openPreview()
    }
    const client = new SfuClient({
      url: wsUrl(),
      room,
      name,
      token: (session.settings.token || '').trim() || undefined,
      // Per tab: a shared id would make a second tab replace (kick) the first one.
      peerId: sessionStorage.getItem(PEER_KEY) || undefined
    })
    bindClient(client)
    session.client = client
    const info = await client.connect()
    sessionStorage.setItem(PEER_KEY, info.peerId)
    session.peerId = info.peerId
    session.roomId = (info.room && info.room.roomId) || room
    session.features = info.features || {}
    session.reconstruction.enabled = !!session.features.reconstruction
    session.reconstruction.autoPin = session.features.reconstructionAutoPin !== false
    session.permissions = info.permissions || []
    session.recording = !!info.recording
    session.peers = (info.room && info.room.peers) || []
    applyHostPeerId((info.room && info.room.hostPeerId) || '')
    session.joined = true
    if (session.settings.layout === 'cinema') {
      session.settings.layout = 'speaker'
      persist()
    }
    session.status = '已加入 ' + session.roomId
    session.statusKind = 'ok'
    previewStream = null
    if (rawCamStream && session.settings.camOn) {
      await applyCameraOutput()
    }
    await publishReadyTracks()
    await refreshPeers()
    startStats()
    return true
  }
  catch (e) {
    reportError(e)
    if (session.client) {
      try {
        await session.client.leave()
      }
      catch (ignore) {
        // The socket is already gone.
      }
    }
    session.client = null
    session.joined = false
    return false
  }
  finally {
    session.joining = false
  }
}

function teardownMedia() {
  stopStats()
  stopBlurPipeline()
  stopStream(rawCamStream)
  if (camStream && camStream !== rawCamStream) {
    stopStream(camStream)
  }
  stopStream(micStream)
  stopStream(screenStream)
  stopStream(previewStream)
  rawCamStream = null
  camStream = null
  micStream = null
  screenStream = null
  previewStream = null
  session.tiles = []
  tileById.clear()
  session.peers = []
  session.camOn = false
  session.micOn = false
  session.screenOn = false
  session.pinnedId = null
  session.snapshot = ''
  session.statsText = ''
  session.activeSpeaker = null
  session.recordingPeers = {}
  session.blurBusy = false
  session.hostPeerId = ''
  Object.assign(session.reconstruction, {
    active: false,
    starting: false,
    sessionId: '',
    targetPeerId: '',
    publisher: '',
    state: '',
    error: '',
    points: 0,
    keyframes: 0,
    fpsIn: 0,
    fpsOut: 0,
    gpuMemMb: 0,
    latencyMs: 0
  })
  session.cinema.active = false
  session.cinema.hostPeerId = ''
  session.cinema.openedAt = 0
  session.cinema.playSource = ''
  session.cinema.paused = false
  session.cinema.movieUrl = ''
  session.cinema.movieName = ''
  session.cinema.ingestPeerId = ''
  session.cinema.moviePeerId = ''
  session.cinema.panelCollapsed = false
  session.cinema.camWasOn = false
  wakeDocumentPause()
  haltDocumentReading()
  clearDocumentState()
  if (cinemaFileStream) {
    cinemaFileStream.getTracks().forEach(t => t.stop())
  }
  if (cinemaFileObjectUrl) {
    URL.revokeObjectURL(cinemaFileObjectUrl)
  }
  cinemaFileVideo = null
  cinemaFileStream = null
  cinemaFileObjectUrl = null
}

function upsertTranslationAudio(info) {
  const trackId = info.trackId || (info.track && info.track.id)
  const row = {
    key: info.streamId + ':' + trackId,
    trackId,
    peerId: info.peerId,
    stream: info.stream,
    rev: Date.now()
  }
  const rest = session.translationAudios.filter(a => a.trackId !== trackId)
  rest.push(row)
  session.translationAudios = rest
}

function setOriginalAudio(peerId, enabled) {
  for (const tile of session.tiles) {
    if (tile.local || tile.peerId !== peerId || !tile.stream) {
      continue
    }
    for (const track of tile.stream.getAudioTracks()) {
      track.enabled = enabled
    }
  }
}

export async function setTranslation(peerId, sourceLang) {
  if (!session.client) {
    return
  }
  if (session.cinema.active && sourceLang) {
    throw new Error('影院模式不支持翻译，请先结束影院')
  }
  const off = !sourceLang
  const targetLang = sourceLang === 'zh' ? 'en' : 'zh'
  await session.client.request('setTranslation', off
    ? { peerId, sourceLang: 'off' }
    : { peerId, sourceLang, targetLang })
  if (off) {
    delete session.translation[peerId]
    setOriginalAudio(peerId, true)
  }
  else {
    session.translation[peerId] = {
      sourceLang,
      targetLang,
      caption: '',
      sourceText: ''
    }
    setOriginalAudio(peerId, false)
  }
  session.playbackRev++
}

/** Turn off every live translation pipe (used when entering cinema). */
async function clearAllTranslations() {
  const ids = Object.keys(session.translation)
  for (const peerId of ids) {
    try {
      await setTranslation(peerId, '')
    }
    catch (e) {
      delete session.translation[peerId]
      setOriginalAudio(peerId, true)
    }
  }
  session.playbackRev++
}

/**
 * Transfer room host to another member. Only the current host can do this
 * (or anyone may claim the seat when it is vacant).
 */
export async function transferHost(peerId) {
  if (!session.client || !peerId) {
    return
  }
  if (peerId === session.peerId && session.hostPeerId === session.peerId) {
    return
  }
  const target = session.peers.find(p => p.peerId === peerId)
  if (!target || target.kind === 'INGEST' || target.kind === 'SIP') {
    throw new Error('只能把房主交给房间里的普通成员')
  }
  if (session.hostPeerId && session.hostPeerId !== session.peerId) {
    throw new Error('只有当前房主可以指定下一位房主')
  }
  const res = await session.client.request('setHost', { peerId })
  applyHostPeerId((res && res.hostPeerId) || peerId)
}

export async function leave() {
  const client = session.client
  session.joined = false
  session.translation = {}
  session.translationAudios = []
  teardownMedia()
  session.client = null
  session.status = '已离开'
  session.statusKind = ''
  if (client) {
    try {
      await client.leave()
    }
    catch (e) {
      // Already disconnected.
    }
  }
}

export async function toggleCam() {
  if (session.screenOn) {
    // 共享画面正占着摄像头那条轨，此时再开摄像头会多出一条视频轨（Android 端会看不到共享）。
    throw new Error('正在共享屏幕，先停止共享再开摄像头')
  }
  if (!session.joined) {
    session.settings.camOn = !session.settings.camOn
    persist()
    await openPreview()
    return
  }
  if (session.camOn && camStream) {
    const track = camStream.getVideoTracks()[0]
    await session.client.unpublish(track)
    await stopBlurPipeline()
    stopStream(rawCamStream)
    if (camStream !== rawCamStream) {
      stopStream(camStream)
    }
    rawCamStream = null
    camStream = null
    removeTile('local-cam')
    session.camOn = false
    session.settings.camOn = false
    persist()
    return
  }
  rawCamStream = await navigator.mediaDevices.getUserMedia({ video: videoConstraints(), audio: false })
  await applyCameraOutput()
  const tile = ensureTile('local-cam', { local: true, peerId: session.peerId, label: '我（摄像头）', stream: camStream })
  tile.stream = camStream
  tile.rev++
  await session.client.publish(camStream, {
    source: 'camera',
    maxBitrateKbps: Number(session.settings.maxBitrateKbps),
    contentHint: 'motion'
  })
  session.camOn = true
  session.settings.camOn = true
  persist()
  await refreshDevices()
}

/**
 * Set camera background effect: off | blur | virtual.
 * Virtual replaces the background with a built-in scene (not an AR "skin").
 */
export async function setBackgroundEffect(effect, virtualKey) {
  const next = effect === 'blur' || effect === 'virtual' ? effect : 'off'
  if (virtualKey && VIRTUAL_BACKGROUNDS[virtualKey]) {
    session.settings.virtualBg = virtualKey
  }
  if (session.settings.backgroundEffect === next && !virtualKey && !session.blurBusy) {
    return
  }
  session.settings.backgroundEffect = next
  persist()
  if (!rawCamStream) {
    if (!session.joined && session.settings.camOn) {
      await openPreview()
    }
    return
  }
  await applyCameraOutput()
  if (!session.joined) {
    previewStream = previewStreamOf()
  }
}

/** Cycle off → blur → virtual → off. */
export async function cycleBackgroundEffect() {
  const order = ['off', 'blur', 'virtual']
  const i = order.indexOf(session.settings.backgroundEffect)
  await setBackgroundEffect(order[(i + 1) % order.length])
}

export async function setVirtualBackground(key) {
  await setBackgroundEffect('virtual', key)
}

export function backgroundEffectLabel() {
  if (session.blurBusy) {
    return '效果加载中…'
  }
  if (session.settings.backgroundEffect === 'blur') {
    return '背景虚化'
  }
  if (session.settings.backgroundEffect === 'virtual') {
    const p = VIRTUAL_BACKGROUNDS[session.settings.virtualBg]
    return '背景·' + ((p && p.label) || '虚拟')
  }
  return '背景效果'
}

export { VIRTUAL_BACKGROUNDS }

/** @deprecated use cycleBackgroundEffect */
export async function toggleBackgroundBlur() {
  await cycleBackgroundEffect()
}

export async function toggleMic() {
  if (!session.joined) {
    session.settings.micOn = !session.settings.micOn
    persist()
    await openPreview()
    return
  }
  if (session.micOn && micStream) {
    const track = micStream.getAudioTracks()[0]
    await session.client.unpublish(track)
    stopStream(micStream)
    micStream = null
    session.micOn = false
    session.settings.micOn = false
    persist()
    return
  }
  micStream = await navigator.mediaDevices.getUserMedia({ audio: audioConstraints(), video: false })
  await session.client.publish(micStream, { source: 'mic' })
  session.micOn = true
  session.settings.micOn = true
  persist()
  await refreshDevices()
}

export async function toggleScreen() {
  if (!session.joined) {
    return
  }
  if (session.screenOn) {
    await stopScreenShare()
    return
  }
  const stream = await navigator.mediaDevices.getDisplayMedia({
    video: { frameRate: 15 },
    audio: true,
    // Chrome/Edge 认这两个字段：不给用户选「当前标签页」，也不允许中途换成别的表面。
    // 整个屏幕仍然可选，那种情况靠本机不渲染来断环。
    selfBrowserSurface: 'exclude',
    surfaceSwitching: 'exclude'
  })
  const video = stream.getVideoTracks()[0]
  if (!video) {
    stopStream(stream)
    return
  }
  screenStream = stream
  video.addEventListener('ended', () => {
    if (session.screenOn) {
      stopScreenShare().catch(reportError)
    }
  })
  // 本地绝不渲染自己的共享流。共享的多半是这块屏幕，捕获源里就含这个页面，
  // 页面再把共享画面画出来，下一帧又被捕获，就成了无限镜中镜。
  if (session.pinnedId === 'local-screen') {
    session.pinnedId = null
  }
  // 共享画面顶替摄像头：换的是同一个 sender 上的轨道，mid 和 source 都不变，
  // 所以 Android 端（只认 camera 轨）不用改也能看到画面，也不多出一条要协商的轨。
  const camTrack = camStream && camStream.getVideoTracks()[0]
  screenReplacedCamera = !!(session.camOn && camTrack)
  try {
    if (screenReplacedCamera) {
      await session.client.replaceTrack(camTrack, video)
      await session.client.setMaxBitrate(video, 1500).catch(() => {})
      await releaseCameraForScreen()
    }
    else {
      await session.client.publish(new MediaStream([video]), {
        source: 'camera',
        maxBitrateKbps: 1500,
        contentHint: 'detail',
        temporalLayers: false
      })
    }
  }
  catch (e) {
    screenStream = null
    session.screenOn = false
    stopStream(stream)
    throw e
  }
  const audio = stream.getAudioTracks()
  if (audio.length) {
    // 系统声音走单独一路 screen-audio，画面已经占了摄像头那条轨。
    session.client.publish(new MediaStream(audio), { source: 'screen' }).catch(() => {})
  }
  session.screenOn = true
}

/** 共享期间把摄像头彻底放掉：设备被占用会亮指示灯，别人也会以为你在拍自己。 */
async function releaseCameraForScreen() {
  await stopBlurPipeline()
  const raw = rawCamStream
  const out = camStream
  rawCamStream = null
  camStream = null
  stopStream(raw)
  if (out && out !== raw) {
    stopStream(out)
  }
  removeTile('local-cam')
  session.camOn = false
}

export async function stopScreenShare() {
  const stream = screenStream
  const video = stream && stream.getVideoTracks()[0]
  const audio = stream ? stream.getAudioTracks() : []
  screenStream = null
  session.screenOn = false
  for (const track of audio) {
    try {
      await session.client.unpublish(track)
    }
    catch (e) {
      // 已经断开
    }
  }
  if (screenReplacedCamera && video) {
    // 摄像头原本是开着的：重新采集，并换回同一个 sender，画面就接上了。
    try {
      rawCamStream = await navigator.mediaDevices.getUserMedia({ video: videoConstraints(), audio: false })
      const raw = rawCamStream.getVideoTracks()[0]
      camStream = new MediaStream([raw])
      await session.client.replaceTrack(video, raw)
      await session.client.setMaxBitrate(raw, Number(session.settings.maxBitrateKbps)).catch(() => {})
      if (session.settings.backgroundEffect !== 'off') {
        await applyCameraOutput()
      }
      const tile = ensureTile('local-cam', { local: true, peerId: session.peerId, label: '我（摄像头）', stream: camStream })
      tile.stream = camStream
      tile.rev++
      session.camOn = true
    }
    catch (e) {
      reportError(e)
    }
  }
  else if (video) {
    try {
      await session.client.unpublish(video)
    }
    catch (e) {
      // 已经断开
    }
  }
  screenReplacedCamera = false
  stopStream(stream)
  removeTile('local-screen')
}

async function swapTrack(stream, kind, constraints, source) {
  const fresh = await navigator.mediaDevices.getUserMedia(constraints)
  const next = fresh.getTracks().find(t => t.kind === kind)
  const prev = stream.getTracks().find(t => t.kind === kind)
  if (prev && session.client) {
    await session.client.replaceTrack(prev, next)
    stream.removeTrack(prev)
    prev.stop()
  }
  stream.addTrack(next)
  if (kind === 'video') {
    const tile = tileById.get(source === 'screen' ? 'local-screen' : 'local-cam')
    if (tile) {
      tile.stream = stream
      tile.rev++
    }
  }
}

export async function setCamera(deviceId) {
  session.settings.cameraId = deviceId
  persist()
  if (!session.joined) {
    if (session.settings.camOn) {
      await openPreview()
    }
    return
  }
  if (!session.camOn) {
    return
  }
  const fresh = await navigator.mediaDevices.getUserMedia({ video: videoConstraints(), audio: false })
  const prevRaw = rawCamStream
  rawCamStream = fresh
  await applyCameraOutput()
  if (prevRaw) {
    stopStream(prevRaw)
  }
  refreshLocalCamTile()
}

export async function setMic(deviceId) {
  session.settings.micId = deviceId
  persist()
  if (!session.joined) {
    if (session.settings.micOn) {
      await openPreview()
    }
    return
  }
  if (!session.micOn || !micStream) {
    return
  }
  await swapTrack(micStream, 'audio', { audio: audioConstraints(), video: false }, 'mic')
}

export function setSpeaker(deviceId) {
  session.settings.speakerId = deviceId
  persist()
}

export async function setBitrate(kbps) {
  session.settings.maxBitrateKbps = Number(kbps)
  persist()
  const track = camStream && camStream.getVideoTracks()[0]
  if (session.client && track) {
    await session.client.setMaxBitrate(track, Number(kbps))
  }
}

export function setLayout(layout) {
  if (layout === 'cinema') {
    enterCinemaMode().catch(reportError)
    return
  }
  if (session.cinema.active && layout !== 'cinema') {
    exitCinemaMode().catch(reportError)
    return
  }
  session.settings.layout = layout
  persist()
}

function isCinemaPayload(data) {
  return !!(data && typeof data === 'object' && data.__cinema__)
}

/** Cinema host is the room host (creator by default, or whoever the previous host designated). */
export function cinemaHostPeerId() {
  return session.hostPeerId || session.cinema.hostPeerId || ''
}

export function isRoomHost() {
  return !!(session.peerId && session.hostPeerId && session.hostPeerId === session.peerId)
}

export function isCinemaHost() {
  if (!session.cinema.active || !session.peerId) {
    return false
  }
  return cinemaHostPeerId() === session.peerId
}

/** Host (or vacant seat claimer) can open cinema; others only watch after it starts. */
export function canStartCinema() {
  if (!(can('ingest') || can('admin') || can('publish'))) {
    return false
  }
  return !session.hostPeerId || isRoomHost()
}

async function broadcastCinemaState(action) {
  if (!session.client) {
    return
  }
  await session.client.sendMessage({
    __cinema__: true,
    action,
    hostPeerId: session.cinema.hostPeerId,
    playSource: session.cinema.playSource || '',
    paused: !!session.cinema.paused,
    movieUrl: session.cinema.movieUrl || '',
    movieName: session.cinema.movieName || '',
    ingestPeerId: session.cinema.ingestPeerId || '',
    moviePeerId: session.cinema.moviePeerId || '',
    active: session.cinema.active,
    docName: session.cinema.playSource === 'doc' ? (session.cinema.docName || '') : '',
    docText: session.cinema.playSource === 'doc' ? (session.cinema.docText || '') : '',
    docIndex: session.cinema.docIndex || 0,
    docLen: session.cinema.docLen || 0,
    openedAt: session.cinema.openedAt || 0
  })
}

async function applyAudienceCameraPolicy() {
  if (!session.cinema.active || isCinemaHost()) {
    return
  }
  if (session.camOn) {
    session.cinema.camWasOn = true
    await toggleCam()
  }
}

async function restoreAudienceCamera() {
  if (!session.cinema.camWasOn) {
    return
  }
  session.cinema.camWasOn = false
  if (!session.camOn && session.joined) {
    try {
      await toggleCam()
    }
    catch (e) {
      // User may deny camera after cinema.
    }
  }
}

async function applyCinemaEnter(hostPeerId, partial) {
  const p = partial || {}
  await clearAllTranslations()
  session.cinema.active = true
  const host = hostPeerId || session.hostPeerId || session.peerId || ''
  session.cinema.hostPeerId = host
  if (host) {
    session.hostPeerId = host
  }
  session.cinema.openedAt = Number(p.openedAt) || session.cinema.openedAt || 0
  session.cinema.playSource = p.playSource || ''
  session.cinema.paused = !!p.paused
  session.cinema.movieUrl = p.movieUrl || ''
  session.cinema.movieName = p.movieName || ''
  session.cinema.ingestPeerId = p.ingestPeerId || ''
  session.cinema.moviePeerId = p.moviePeerId || ''
  if ((p.playSource || '') === 'doc') {
    session.cinema.docName = p.docName || p.movieName || '文档'
    session.cinema.docText = p.docText || ''
    session.cinema.docIndex = Number(p.docIndex) || 0
    session.cinema.docLen = Number(p.docLen) || 0
    session.cinema.docStatus = ''
  }
  else {
    clearDocumentState()
  }
  session.settings.layout = 'cinema'
  persist()
  await applyAudienceCameraPolicy()
  pinCinemaStage()
}

async function applyCinemaExit(restoreCam) {
  const wasAudience = session.cinema.active && !isCinemaHost()
  if (isCinemaHost()) {
    await stopCinemaPlaybackLocal()
  }
  session.cinema.active = false
  session.cinema.hostPeerId = ''
  session.cinema.openedAt = 0
  session.cinema.playSource = ''
  session.cinema.paused = false
  session.cinema.movieUrl = ''
  session.cinema.movieName = ''
  session.cinema.ingestPeerId = ''
  session.cinema.moviePeerId = ''
  clearDocumentState()
  session.cinema.panelCollapsed = false
  wakeDocumentPause()
  if (session.settings.layout === 'cinema') {
    session.settings.layout = 'speaker'
    persist()
  }
  if (restoreCam && wasAudience) {
    await restoreAudienceCamera()
  }
  else {
    session.cinema.camWasOn = false
  }
}

function cinemaMovieTileId(peerId) {
  if (!peerId) {
    return null
  }
  const cinema = session.tiles.find(t =>
    t.peerId === peerId && t.tracks.some(x => x.source && String(x.source).startsWith('cinema')))
  if (cinema) {
    return cinema.streamId
  }
  const any = session.tiles.find(t => t.peerId === peerId)
  return any ? any.streamId : null
}

function pinCinemaStage() {
  const local = tileById.get('local-cinema')
  if (local) {
    session.pinnedId = local.streamId
    return
  }
  if (session.cinema.ingestPeerId) {
    const id = cinemaMovieTileId(session.cinema.ingestPeerId)
    if (id) {
      session.pinnedId = id
      return
    }
  }
  if (session.cinema.moviePeerId) {
    const id = cinemaMovieTileId(session.cinema.moviePeerId)
    if (id) {
      session.pinnedId = id
    }
  }
}

async function handleCinemaMessage(from, data) {
  const action = data.action
  if (action === 'enter' || action === 'sync') {
    if (!data.active && action === 'sync') {
      await applyCinemaExit(true)
      return
    }
    const incomingAt = Number(data.openedAt) || 0
    const mine = Number(session.cinema.openedAt) || 0
    if (session.cinema.active && isCinemaHost() && mine && incomingAt > mine
        && data.hostPeerId && data.hostPeerId !== session.peerId) {
      return
    }
    await applyCinemaEnter(data.hostPeerId || from, data)
    if (action === 'enter') {
      note('进入影院模式（房主：' + peerName(data.hostPeerId || from) + '）', true)
    }
    return
  }
  if (action === 'play') {
    session.cinema.playSource = data.playSource || ''
    session.cinema.paused = !!data.paused
    session.cinema.movieUrl = data.movieUrl || ''
    session.cinema.movieName = data.movieName || ''
    session.cinema.ingestPeerId = data.ingestPeerId || ''
    session.cinema.moviePeerId = data.moviePeerId || data.hostPeerId || from
    session.cinema.hostPeerId = data.hostPeerId || session.cinema.hostPeerId || from
    if ((data.playSource || '') === 'doc') {
      session.cinema.docName = data.docName || data.movieName || '文档'
      session.cinema.docText = data.docText || ''
      session.cinema.docIndex = Number(data.docIndex) || 0
      session.cinema.docLen = Number(data.docLen) || 0
      session.cinema.docStatus = ''
    }
    else {
      clearDocumentState()
    }
    session.cinema.active = true
    session.settings.layout = 'cinema'
    pinCinemaStage()
    // play 信令通常早于视频轨到达；延后几次钉住舞台，避免一直停在「等待」或误用房主麦轨
    ;[300, 800, 1600, 3200].forEach(ms => setTimeout(() => {
      if (session.cinema.active && session.cinema.playSource) {
        pinCinemaStage()
      }
    }, ms))
    note((data.playSource === 'doc' ? '开始朗读：' : '开始播放：')
      + (session.cinema.movieName || session.cinema.movieUrl || '影片'), true)
    await applyAudienceCameraPolicy()
    session.playbackRev++
    return
  }
  if (action === 'pause' || action === 'resume') {
    applyCinemaPaused(action === 'pause', false)
    note(action === 'pause' ? '房主已暂停放映' : '房主继续放映', true)
    return
  }
  if (action === 'docAt') {
    const index = Number(data.docIndex) || 0
    const len = Number(data.docLen) || 0
    const due = Math.max(Date.now() + 220, docCursorDue + 30)
    docCursorDue = due
    setTimeout(() => {
      if (session.cinema.playSource !== 'doc' || !session.cinema.active || session.cinema.paused) {
        return
      }
      if (index >= (session.cinema.docIndex || 0)) {
        session.cinema.docIndex = index
        session.cinema.docLen = len
      }
    }, Math.max(0, due - Date.now()))
    return
  }
  if (action === 'stop') {
    session.cinema.playSource = ''
    session.cinema.paused = false
    session.cinema.movieUrl = ''
    session.cinema.movieName = ''
    session.cinema.ingestPeerId = ''
    session.cinema.moviePeerId = ''
    clearDocumentState()
    note('已停止播放', true)
    session.playbackRev++
    return
  }
  if (action === 'exit') {
    await applyCinemaExit(true)
    note('影院模式已结束', true)
  }
}

let docCursorDue = 0
/** Resolvers waiting while document reading is paused. */
let docPauseWaiters = []

function wakeDocumentPause() {
  const waiters = docPauseWaiters
  docPauseWaiters = []
  for (const resolve of waiters) {
    resolve()
  }
}

function waitIfDocumentPaused() {
  if (!session.cinema.paused) {
    return Promise.resolve()
  }
  return new Promise(resolve => {
    docPauseWaiters.push(resolve)
  })
}

/**
 * Apply pause/resume for the current programme.
 * @param {boolean} paused
 * @param {boolean} asHost when true, drive the local source (file / AudioContext)
 */
function applyCinemaPaused(paused, asHost) {
  session.cinema.paused = !!paused
  if (asHost) {
    if (session.cinema.playSource === 'file' && cinemaFileVideo) {
      if (paused) {
        cinemaFileVideo.pause()
      }
      else {
        cinemaFileVideo.play().catch(() => {})
      }
    }
    if (session.cinema.playSource === 'doc' && docAudioCtx) {
      if (paused) {
        docAudioCtx.suspend().catch(() => {})
      }
      else {
        docAudioCtx.resume().catch(() => {})
        wakeDocumentPause()
      }
    }
  }
  else if (!paused) {
    wakeDocumentPause()
  }
  if (session.cinema.playSource === 'doc') {
    if (paused && session.cinema.docStatus && !String(session.cinema.docStatus).includes('已暂停')) {
      session.cinema.docStatus = '已暂停'
    }
    else if (!paused && session.cinema.docStatus === '已暂停') {
      session.cinema.docStatus = '正在朗读'
    }
  }
  session.playbackRev++
}

function haltDocumentReading() {
  docToken++
  docCursorDue = 0
  wakeDocumentPause()
  if (docTimer) {
    clearInterval(docTimer)
  }
  docTimer = null
  docSend = null
  for (const node of docSources) {
    try {
      node.stop()
    }
    catch (e) {
      // already stopped
    }
  }
  docSources = []
  const ctx = docAudioCtx
  docAudioCtx = null
  if (ctx) {
    ctx.close().catch(() => {})
  }
}

function clearDocumentState() {
  session.cinema.docName = ''
  session.cinema.docText = ''
  session.cinema.docIndex = 0
  session.cinema.docLen = 0
  session.cinema.docStatus = ''
}

async function stopCinemaPlaybackLocal() {
  session.cinema.paused = false
  wakeDocumentPause()
  haltDocumentReading()
  clearDocumentState()
  if (session.cinema.ingestPeerId) {
    try {
      await stopIngest(session.cinema.ingestPeerId)
    }
    catch (e) {
      // already stopped
    }
  }
  if (cinemaFileStream && session.client) {
    try {
      await session.client.unpublish('cinema')
    }
    catch (e) {
      // ignore
    }
  }
  if (cinemaFileStream) {
    cinemaFileStream.getTracks().forEach(t => t.stop())
  }
  if (cinemaFileVideo) {
    try {
      cinemaFileVideo.pause()
      cinemaFileVideo.removeAttribute('src')
      cinemaFileVideo.load()
    }
    catch (e) {
      // ignore
    }
    cinemaFileVideo = null
  }
  if (cinemaFileObjectUrl) {
    URL.revokeObjectURL(cinemaFileObjectUrl)
    cinemaFileObjectUrl = null
  }
  cinemaFileStream = null
  removeTile('local-cinema')
}

/** 开启影院。房主是房间创建者，或由上一任房主指定的人。 */
export async function enterCinemaMode() {
  if (!session.joined) {
    return
  }
  if (session.cinema.active) {
    session.settings.layout = 'cinema'
    persist()
    return
  }
  if (!canStartCinema()) {
    throw new Error(session.hostPeerId
      ? '只有房主可以开启影院模式'
      : '当前权限无法开启影院模式')
  }
  if (!session.hostPeerId) {
    await transferHost(session.peerId)
  }
  const host = session.hostPeerId || session.peerId
  await applyCinemaEnter(host, { openedAt: Date.now() })
  note(host === session.peerId
    ? '你是房主，可以在下方播放或朗读，也可把房主交给其他人'
    : ('已进入影院，房主：' + peerName(host)), true)
  await broadcastCinemaState('enter')
}

export async function exitCinemaMode() {
  if (!session.cinema.active) {
    return
  }
  const host = isCinemaHost()
  await applyCinemaExit(true)
  if (host) {
    await broadcastCinemaState('exit')
    note('你结束了影院模式', true)
  }
}

export function setCinemaPanelCollapsed(collapsed) {
  session.cinema.panelCollapsed = !!collapsed
}

/** Host pauses or resumes the current cinema programme; audience follows via signaling. */
export async function toggleCinemaPause() {
  if (!isCinemaHost()) {
    throw new Error('只有房主可以暂停或继续放映')
  }
  if (!session.cinema.playSource) {
    throw new Error('当前没有正在放映的内容')
  }
  const next = !session.cinema.paused
  applyCinemaPaused(next, true)
  await broadcastCinemaState(next ? 'pause' : 'resume')
  note(next ? '已暂停，可随时继续' : '已继续放映', true)
}

/**
 * 房主播放本地影片：浏览器选文件 → captureStream 发布，房间内所有人都能看。
 * @param {File} file
 */
export async function startCinemaLocalFile(file) {
  if (!isCinemaHost()) {
    throw new Error('只有房主可以播放电影')
  }
  if (!file) {
    throw new Error('请选择本地视频文件')
  }
  if (!can('publish') && !can('admin')) {
    throw new Error('当前权限无法发布本地影片')
  }
  await stopCinemaPlaybackLocal()

  const objectUrl = URL.createObjectURL(file)
  const video = document.createElement('video')
  video.src = objectUrl
  video.loop = true
  video.muted = false
  video.playsInline = true
  video.crossOrigin = 'anonymous'
  await new Promise((resolve, reject) => {
    video.onloadeddata = () => resolve()
    video.onerror = () => reject(new Error('无法读取该视频文件，请换一种格式（如 mp4）'))
  })
  try {
    await video.play()
  }
  catch (e) {
    URL.revokeObjectURL(objectUrl)
    throw new Error('浏览器无法自动播放该文件，请换 mp4/webm 后再试')
  }
  if (typeof video.captureStream !== 'function' && typeof video.mozCaptureStream !== 'function') {
    video.pause()
    URL.revokeObjectURL(objectUrl)
    throw new Error('当前浏览器不支持本地影片推流（需要 captureStream）')
  }
  const stream = (video.captureStream || video.mozCaptureStream).call(video)
  if (!stream.getVideoTracks().length) {
    video.pause()
    URL.revokeObjectURL(objectUrl)
    throw new Error('未能从文件捕获视频轨')
  }

  cinemaFileVideo = video
  cinemaFileStream = stream
  cinemaFileObjectUrl = objectUrl

  const tile = ensureTile('local-cinema', {
    local: true,
    peerId: session.peerId,
    label: '电影 · ' + (file.name || '本地文件'),
    stream
  })
  tile.stream = stream
  tile.rev++
  session.pinnedId = 'local-cinema'

  await session.client.publish(stream, {
    source: 'cinema',
    maxBitrateKbps: 2500,
    contentHint: 'detail',
    temporalLayers: false
  })

  session.cinema.playSource = 'file'
  session.cinema.paused = false
  session.cinema.movieUrl = file.name || 'local'
  session.cinema.movieName = file.name || '本地影片'
  session.cinema.ingestPeerId = ''
  session.cinema.moviePeerId = session.peerId
  note('已播放本地影片：' + session.cinema.movieName, true)
  await broadcastCinemaState('play')
}

/**
 * 房主播放网络流：rtsp / rtmp / http(s) 或服务器 media 目录文件名，经 ingest 全员观看。
 */
export async function startCinemaStream(url) {
  if (!isCinemaHost()) {
    throw new Error('只有房主可以播放电影')
  }
  const value = (url || '').trim()
  if (!value) {
    throw new Error('请填写 rtsp/rtmp/http 地址，或 media 目录文件名')
  }
  if (!can('ingest') && !can('admin')) {
    throw new Error('当前权限无法接入网络流（需要 ingest）')
  }
  await stopCinemaPlaybackLocal()

  const result = await session.client.startIngest(value, value.split(/[\\/]/).pop() || 'movie', true)
  const ingestPeerId = (result && (result.peerId || result.id)) || ''
  session.cinema.playSource = 'stream'
  session.cinema.paused = false
  session.cinema.movieUrl = value
  session.cinema.movieName = value.split(/[\\/]/).pop() || value
  session.cinema.ingestPeerId = ingestPeerId
  session.cinema.moviePeerId = ingestPeerId
  await refreshPeers()
  setTimeout(() => pinCinemaStage(), 800)
  note('已播放网络流：' + value, true)
  await broadcastCinemaState('play')
  return result
}

const DOC_CHAR_LIMIT = 20000
const DOC_CHUNK = 320

/**
 * 房主阅读 Word / txt：合成语音推给其他人，屏幕文字跟读到的字一起变黄。
 * @param {File} file
 */
export async function startCinemaDocument(file) {
  if (!isCinemaHost()) {
    throw new Error('只有房主可以阅读文档')
  }
  if (!file) {
    throw new Error('请选择 Word 或 txt 文件')
  }
  if (!can('publish') && !can('admin')) {
    throw new Error('当前权限无法发布朗读')
  }
  const ctx = new AudioContext()
  try {
    await ctx.resume()
  }
  catch (e) {
    // resumed again before the first buffer plays
  }
  let raw = ''
  try {
    raw = normalizeDocText(await readDocumentFile(file))
  }
  catch (e) {
    ctx.close().catch(() => {})
    throw e
  }
  const truncated = raw.length > DOC_CHAR_LIMIT
  const text = truncated ? raw.slice(0, DOC_CHAR_LIMIT) : raw
  const parts = splitDocument(text)
  if (!raw || !parts.length) {
    ctx.close().catch(() => {})
    throw new Error('文档是空的')
  }

  await stopCinemaPlaybackLocal()
  const token = docToken
  docAudioCtx = ctx
  if (ctx.state === 'suspended') {
    await ctx.resume().catch(() => {})
  }
  const speaker = session.settings.speakerId
  if (speaker && ctx.setSinkId) {
    await ctx.setSinkId(speaker).catch(() => {})
  }

  session.cinema.playSource = 'doc'
  session.cinema.paused = false
  session.cinema.movieUrl = ''
  session.cinema.movieName = file.name || '文档'
  session.cinema.docName = file.name || '文档'
  session.cinema.docText = text
  session.cinema.docIndex = 0
  session.cinema.docLen = 0
  session.cinema.docStatus = '正在连接朗读…'
  session.cinema.ingestPeerId = ''
  session.cinema.moviePeerId = session.peerId
  await broadcastCinemaState('play')

  const dest = ctx.createMediaStreamDestination()
  cinemaFileStream = dest.stream
  const windows = []
  const progress = { done: false }
  try {
    const published = await readDocumentStream(text, token, ctx, dest, windows, progress, truncated)
    if (token !== docToken) {
      return
    }
    if (!published) {
      throw new Error('没有可朗读的内容')
    }
  }
  catch (e) {
    if (token !== docToken) {
      return
    }
    await stopCinemaPlaybackLocal()
    session.cinema.playSource = ''
    session.cinema.movieName = ''
    session.cinema.movieUrl = ''
    session.cinema.moviePeerId = ''
    broadcastCinemaState('stop').catch(() => {})
    throw e
  }
}

function normalizeDocText(raw) {
  return String(raw || '').replace(/\u0000/g, '').replace(/\r\n/g, '\n').replace(/\r/g, '\n').trim()
}

function splitDocument(text) {
  const parts = []
  let i = 0
  while (i < text.length) {
    let end = Math.min(text.length, i + DOC_CHUNK)
    if (end < text.length) {
      const slice = text.slice(i, end)
      let cut = -1
      for (const br of ['。', '！', '？', '\n', '；', '!', '?', '.']) {
        cut = Math.max(cut, slice.lastIndexOf(br))
      }
      if (cut >= 40) {
        end = i + cut + 1
      }
    }
    const piece = text.slice(i, end)
    if (piece.trim()) {
      parts.push({ start: i, text: piece })
    }
    i = end
  }
  return parts
}

async function readDocumentStream(text, token, ctx, dest, windows, progress, truncated) {
  const res = await fetch('/api/reading/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ text })
  })
  if (!res.ok || !res.body) {
    const body = await res.json().catch(() => ({}))
    throw new Error(body.message || '朗读合成失败')
  }
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buf = ''
  let cursor = ctx.currentTime + 0.12
  let published = false
  const clauses = new Map()
  const status = truncated ? '正在朗读（已截取前 2 万字）' : '正在朗读'
  while (true) {
    if (token !== docToken || !docAudioCtx) {
      reader.cancel().catch(() => {})
      return published
    }
    await waitIfDocumentPaused()
    if (token !== docToken || !docAudioCtx) {
      reader.cancel().catch(() => {})
      return published
    }
    const got = await reader.read()
    if (got.done) {
      break
    }
    buf += decoder.decode(got.value, { stream: true })
    let nl = buf.indexOf('\n')
    while (nl >= 0) {
      const line = buf.slice(0, nl).trim()
      buf = buf.slice(nl + 1)
      nl = buf.indexOf('\n')
      if (!line) {
        continue
      }
      await waitIfDocumentPaused()
      if (token !== docToken || !docAudioCtx) {
        reader.cancel().catch(() => {})
        return published
      }
      const msg = JSON.parse(line)
      if (msg.type === 'error') {
        throw new Error(msg.message || '朗读合成失败')
      }
      if (msg.type === 'end') {
        progress.done = true
        continue
      }
      if (msg.type !== 'chunk' || !msg.pcmBase64) {
        continue
      }
      const audioBuf = pcmToAudioBuffer(ctx, msg.pcmBase64, msg.sampleRate || 22050)
      if (audioBuf.duration <= 0) {
        continue
      }
      if (ctx.state === 'suspended' && !session.cinema.paused) {
        await ctx.resume()
      }
      const node = ctx.createBufferSource()
      node.buffer = audioBuf
      node.connect(dest)
      node.connect(ctx.destination)
      const startAt = Math.max(cursor, ctx.currentTime + 0.04)
      node.start(startAt)
      docSources.push(node)
      const key = (msg.textStart || 0) + ':' + (msg.textEnd || 0)
      let clause = clauses.get(key)
      if (!clause) {
        clause = {
          startAt,
          duration: 0,
          textStart: msg.textStart || 0,
          textEnd: msg.textEnd || 0,
          marks: [],
          assigned: 0,
          closed: false
        }
        clauses.set(key, clause)
        windows.push(clause)
      }
      const offset = Math.max(0, startAt - clause.startAt)
      appendDocumentMarks(clause, text, offset, audioBuf.duration, !!msg.final)
      clause.duration = Math.max(clause.duration, offset + audioBuf.duration)
      if (msg.final) {
        clause.closed = true
      }
      cursor = startAt + audioBuf.duration
      if (!published) {
        await session.client.publish(dest.stream, { source: 'cinema' })
        if (token !== docToken) {
          reader.cancel().catch(() => {})
          return false
        }
        published = true
        session.cinema.docStatus = status
        startDocumentClock(token, windows, text.length, progress)
        note('开始朗读：' + (session.cinema.docName || '文档'), true)
      }
    }
  }
  progress.done = true
  return published
}

function pcmToAudioBuffer(ctx, b64, sampleRate) {
  const raw = atob(b64)
  const bytes = new Uint8Array(raw.length)
  for (let i = 0; i < raw.length; i++) {
    bytes[i] = raw.charCodeAt(i)
  }
  const samples = Math.floor(bytes.length / 2)
  const audioBuf = ctx.createBuffer(1, Math.max(1, samples), sampleRate)
  if (!samples) {
    return audioBuf
  }
  const channel = audioBuf.getChannelData(0)
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  for (let i = 0; i < samples; i++) {
    channel[i] = view.getInt16(i * 2, true) / 32768
  }
  return audioBuf
}

function appendDocumentMarks(clause, text, offset, added, final) {
  const piece = text.slice(clause.textStart, clause.textEnd)
  const indexes = []
  for (let i = 0; i < piece.length; i++) {
    if (!/\s/.test(piece[i])) {
      indexes.push(i)
    }
  }
  const remaining = indexes.length - clause.assigned
  if (remaining <= 0) {
    return
  }
  let give = remaining
  if (!final && remaining > 1) {
    give = Math.max(1, Math.round(added * 4.5))
    if (give >= remaining) {
      give = remaining - 1
    }
  }
  const startMs = Math.round(offset * 1000)
  const step = give > 1 ? (added * 1000) / give : 0
  for (let n = 0; n < give; n++) {
    clause.marks.push({
      pos: indexes[clause.assigned + n],
      len: 1,
      ms: Math.round(startMs + n * step)
    })
  }
  clause.assigned += give
}

async function requestDocumentSpeech(text) {
  const res = await fetch('/api/reading/speak', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ text })
  })
  const body = await res.json().catch(() => ({}))
  if (!res.ok) {
    throw new Error(body.message || '朗读合成失败')
  }
  if (!body.wavBase64) {
    throw new Error('朗读合成没有返回音频')
  }
  const raw = atob(body.wavBase64)
  const bytes = new Uint8Array(raw.length)
  for (let i = 0; i < raw.length; i++) {
    bytes[i] = raw.charCodeAt(i)
  }
  return { wav: bytes.buffer, marks: Array.isArray(body.marks) ? body.marks : [] }
}

function startDocumentClock(token, windows, total, progress) {
  let lastIndex = -1
  let lastLen = -1
  let lastSentIndex = -1
  let lastSentLen = -1
  if (docTimer) {
    clearInterval(docTimer)
  }
  docTimer = setInterval(() => {
    if (token !== docToken || !docAudioCtx || session.cinema.paused) {
      return
    }
    const now = docAudioCtx.currentTime
    let index = 0
    let len = 0
    let finished = !!(progress && progress.done) && windows.length > 0
    for (const w of windows) {
      if (now + 0.03 < w.startAt) {
        finished = false
        break
      }
      if (now >= w.startAt + w.duration) {
        if (!w.closed) {
          finished = false
          const last = w.marks.length ? w.marks[w.marks.length - 1] : null
          index = w.textStart + (last ? last.pos : 0)
          len = last ? (last.len || 1) : 1
          break
        }
        index = w.textEnd
        len = 0
        continue
      }
      finished = false
      const ms = (now - w.startAt) * 1000
      let pos = 0
      let span = 1
      if (w.marks.length) {
        for (const mark of w.marks) {
          if (mark.ms <= ms + 40) {
            pos = mark.pos || 0
            span = mark.len || 1
          }
          else {
            break
          }
        }
      }
      else {
        const ratio = Math.min(1, ms / Math.max(1, w.duration * 1000))
        pos = Math.floor(ratio * Math.max(1, w.textEnd - w.textStart))
        span = 1
      }
      const room = Math.max(1, w.textEnd - w.textStart - pos)
      index = w.textStart + pos
      len = Math.max(1, Math.min(span, room))
      break
    }
    if (finished) {
      index = total
      len = 0
      session.cinema.docStatus = '朗读结束'
    }
    if (index !== lastIndex || len !== lastLen) {
      lastIndex = index
      lastLen = len
      session.cinema.docIndex = index
      session.cinema.docLen = len
    }
    if (session.client && !docSend && (index !== lastSentIndex || len !== lastSentLen)) {
      const sendIndex = index
      const sendLen = len
      docSend = session.client.sendMessage({
        __cinema__: true,
        action: 'docAt',
        docIndex: sendIndex,
        docLen: sendLen
      }).then(() => {
        lastSentIndex = sendIndex
        lastSentLen = sendLen
      }).catch(() => {}).finally(() => {
        docSend = null
      })
    }
    if (finished && lastSentIndex === index && lastSentLen === len) {
      clearInterval(docTimer)
      docTimer = null
    }
  }, 80)
}

/** @deprecated 请用 startCinemaLocalFile / startCinemaStream */
export async function startCinemaMovie(urlOrFile) {
  if (urlOrFile && typeof urlOrFile === 'object' && urlOrFile.name) {
    return startCinemaLocalFile(urlOrFile)
  }
  return startCinemaStream(urlOrFile)
}

export async function stopCinemaMovie() {
  if (!isCinemaHost()) {
    throw new Error('只有房主可以停止电影')
  }
  await stopCinemaPlaybackLocal()
  session.cinema.playSource = ''
  session.cinema.paused = false
  session.cinema.movieUrl = ''
  session.cinema.movieName = ''
  session.cinema.ingestPeerId = ''
  session.cinema.moviePeerId = ''
  await broadcastCinemaState('stop')
  note('已停止播放', true)
}

function tileLooksLikeCinema(t) {
  if (!t || t.local) {
    return false
  }
  if (t.streamId && String(t.streamId).endsWith('-cinema')) {
    return true
  }
  if (t.tracks.some(x => x.source && String(x.source).startsWith('cinema'))) {
    return true
  }
  // Ingest movie peer: any video from that peer is the stage.
  if (session.cinema.ingestPeerId && t.peerId === session.cinema.ingestPeerId) {
    return true
  }
  return false
}

export function cinemaStageTile() {
  const local = tileById.get('local-cinema')
  if (local && local.stream) {
    return local
  }
  // Prefer a tile that is actually the movie — never fall back to the host's mic/cam tile
  // (that caused "audio only / black stage" until rejoin when play signaling beat the video track).
  const cinemaRemote = session.tiles.find(t => tileLooksLikeCinema(t))
  if (cinemaRemote) {
    return cinemaRemote
  }
  if (session.cinema.moviePeerId) {
    const byCinema = session.tiles.find(t =>
      !t.local
      && t.peerId === session.cinema.moviePeerId
      && (
        (t.streamId && String(t.streamId).endsWith('-cinema'))
        || t.tracks.some(x => x.source && String(x.source).startsWith('cinema'))
        || (session.cinema.playSource === 'stream' && t.stream
          && t.stream.getVideoTracks().some(v => v.readyState !== 'ended'))
      ))
    if (byCinema) {
      return byCinema
    }
  }
  return null
}

/**
 * Member tiles under the cinema stage (avatars / cams). Audio is played by RemoteAudioBus, not these tiles.
 */
export function cinemaMemberTiles() {
  const stage = cinemaStageTile()
  const stageId = stage && stage.streamId
  return session.tiles.filter(t => {
    if (t.streamId === 'local-cinema') {
      return false
    }
    if (stageId && t.streamId === stageId) {
      return false
    }
    if (t.local && t.streamId === 'local-cam') {
      return false
    }
    if (session.cinema.playSource === 'doc' && tileLooksLikeCinema(t)
      && !(t.stream && t.stream.getVideoTracks().some(v => v.readyState !== 'ended'))) {
      return false
    }
    return !!(t.stream && (
      t.stream.getAudioTracks().some(a => a.readyState !== 'ended')
      || t.stream.getVideoTracks().some(v => v.readyState !== 'ended')
    ))
  })
}

/**
 * Every remote audio track to play. One entry per track so several mics are audible at once.
 * Video tiles stay muted; Chromium often only renders audio from a single <video>.
 */
const remoteAudioStreamByTrack = new Map()

export function remoteAudioSources() {
  const live = new Set()
  const out = []
  void session.playbackRev
  // 译文只在非影院、且选中对方语言时播放。影院模式一律原声。
  for (const extra of session.translationAudios) {
    const stream = extra.stream
    if (!stream) {
      continue
    }
    const on = !session.cinema.active && !!session.translation[extra.peerId]
    for (const track of stream.getAudioTracks()) {
      if (track.readyState === 'ended') {
        continue
      }
      track.enabled = on
      if (!on) {
        continue
      }
      live.add(track.id)
      let isolated = remoteAudioStreamByTrack.get(track.id)
      if (!isolated || isolated.getAudioTracks()[0] !== track) {
        isolated = new MediaStream([track])
        remoteAudioStreamByTrack.set(track.id, isolated)
      }
      out.push({
        key: extra.key,
        trackId: track.id,
        peerId: extra.peerId,
        stream: isolated,
        rev: extra.rev
      })
    }
  }
  for (const tile of session.tiles) {
    void tile.rev
    if (tile.local || !tile.stream) {
      continue
    }
    const original = session.cinema.active || !session.translation[tile.peerId]
    const cinemaTile = (tile.streamId && String(tile.streamId).endsWith('-cinema'))
      || tile.tracks.some(x => x.source && String(x.source).startsWith('cinema'))
    const liveVideo = tile.stream.getVideoTracks().some(t => t.readyState !== 'ended')
    for (const track of tile.stream.getAudioTracks()) {
      if (track.readyState === 'ended') {
        continue
      }
      // Cinema pause mutes the programme audio for every listener; mics stay on.
      const play = cinemaTile
        ? !(session.cinema.active && session.cinema.paused)
        : original
      track.enabled = play
      // Audio-only peers (a SIP call has no camera) do not play through a <video>.
      if (liveVideo || !play) {
        continue
      }
      live.add(track.id)
      let isolated = remoteAudioStreamByTrack.get(track.id)
      if (!isolated || isolated.getAudioTracks()[0] !== track) {
        isolated = new MediaStream([track])
        remoteAudioStreamByTrack.set(track.id, isolated)
      }
      out.push({
        key: tile.streamId + ':' + track.id,
        trackId: track.id,
        peerId: tile.peerId,
        stream: isolated,
        rev: tile.rev
      })
    }
  }
  for (const id of [...remoteAudioStreamByTrack.keys()]) {
    if (!live.has(id)) {
      remoteAudioStreamByTrack.delete(id)
    }
  }
  return out
}

/** True if this peer currently publishes a mic/cinema/screen audio track. */
export function peerHasAudio(peerId) {
  const peer = session.peers.find(p => p.peerId === peerId)
  if (peer && Array.isArray(peer.tracks)) {
    return peer.tracks.some(t => t.kind === 'audio' || (t.source && /mic|audio|cinema/i.test(String(t.source))))
  }
  return session.tiles.some(t =>
    !t.local && t.peerId === peerId && t.stream
    && t.stream.getAudioTracks().some(a => a.readyState !== 'ended'))
}

export function togglePin(streamId) {
  session.pinnedId = session.pinnedId === streamId ? null : streamId
}

/** Starts 3D reconstruction for one publisher (host/admin only — enforced by the SFU as well). */
export async function startReconstruction(peerId, mode, autoPin) {
  if (!session.client) {
    return null
  }
  const recon = session.reconstruction
  recon.error = ''
  recon.starting = true
  recon.targetPeerId = peerId || ''
  try {
    const result = await session.client.startReconstruction(peerId, mode, autoPin)
    applyReconEvent(result)
    return result
  }
  catch (e) {
    recon.starting = false
    recon.active = false
    recon.error = (e && e.message) || String(e)
    reportError(e)
    throw e
  }
}

export async function stopReconstruction() {
  const recon = session.reconstruction
  if (!session.client || !recon.sessionId) {
    return
  }
  await session.client.stopReconstruction(recon.sessionId)
  applyReconEvent({ sessionId: recon.sessionId, state: 'stopped' })
}

/** Pulls points/fps/latency/GPU memory from the sidecar and republishes them to the room. */
export async function refreshReconstructionStatus() {
  const recon = session.reconstruction
  if (!session.client || !recon.sessionId) {
    return null
  }
  const result = await session.client.reconstructionStatus(recon.sessionId)
  applyReconEvent(result)
  return result
}

function remoteVideo(tile) {
  return tile.tracks.find(t => t.kind === 'video') || null
}

export async function setTileQuality(tile, preset) {
  const video = remoteVideo(tile)
  if (!video) {
    return
  }
  tile.quality = preset
  await session.client.setQuality(video.trackId, QUALITY[preset] || QUALITY.auto)
}

export async function togglePause(tile) {
  const ids = tile.tracks.map(t => t.trackId)
  if (!ids.length) {
    return
  }
  tile.paused = !tile.paused
  try {
    await (tile.paused ? session.client.pause(ids) : session.client.resume(ids))
  }
  catch (e) {
    tile.paused = !tile.paused
    throw e
  }
}

export async function takeSnapshot(tile) {
  const video = remoteVideo(tile)
  if (!video) {
    return
  }
  session.snapshot = await session.client.snapshot(video.trackId, 960)
}

export function clearSnapshot() {
  session.snapshot = ''
}

export async function toggleTileRecord(tile) {
  const any = tile.tracks[0]
  if (!any) {
    return
  }
  if (session.recordingPeers[any.peerId]) {
    await session.client.stopRecording('peer', any.peerId)
  }
  else {
    await session.client.startRecording('peer', any.peerId)
  }
}

export async function toggleRoomRecord() {
  if (session.recording) {
    await session.client.stopRecording('room')
  }
  else {
    await session.client.startRecording('room')
  }
}

export async function sendChat(text) {
  const value = (text || '').trim()
  if (!value || !session.client) {
    return
  }
  await session.client.sendMessage(value)
  note('我：' + value, false)
}

export async function startIngest(url) {
  const value = (url || '').trim()
  if (!value) {
    return
  }
  await session.client.startIngest(value, value.split('/').pop(), true)
  note('已接入 ' + value, true)
}

export async function stopIngest(peerId) {
  await session.client.stopIngest(peerId)
}

export async function sipCall(number, follow) {
  const value = (number || '').trim()
  if (!value) {
    return
  }
  await session.client.sipCall(value, { follow: follow || 'me' })
}

export async function sipHangup(peerId) {
  await session.client.sipHangup(peerId)
}

export async function kick(peerId) {
  await session.client.kick(peerId)
}

export async function loadStats() {
  session.statsText = JSON.stringify(await session.client.getStats(), null, 2)
}

export function stageTile() {
  if (session.pinnedId) {
    const pinned = session.tiles.find(t => t.streamId === session.pinnedId)
    if (pinned) {
      return pinned
    }
  }
  if (session.activeSpeaker) {
    const speaking = session.tiles.find(t => t.speaking)
    if (speaking) {
      return speaking
    }
  }
  return session.tiles.find(t => !t.local) || session.tiles[0] || null
}
