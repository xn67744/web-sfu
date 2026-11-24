<template>
  <article
    class="tile"
    :class="{ speaking: tile.speaking, local: tile.local, pinned, stage, compact, screen: isScreen, mirror: mirrored, novideo: !hasVideo }"
  >
    <video ref="el" autoplay playsinline muted></video>
    <div v-if="!hasVideo" class="avatar" :style="{ '--hue': hue }">
      <span class="avatar-face">{{ initial }}</span>
    </div>
    <div class="nameplate">
      <span class="mic-state" :class="{ off: micOff, live: tile.speaking }">
        <Icon :name="micOff ? 'mic-off' : 'mic'" :size="compact ? 12 : 14" />
      </span>
      <span class="name">{{ tile.label }}</span>
      <span v-if="tile.local && !String(tile.label).startsWith('我')" class="tag">我</span>
      <span v-if="tile.recon" class="tag recon">3D</span>
      <span v-if="pinned" class="tag accent">已固定</span>
      <span v-if="tile.paused" class="tag warn">已暂停</span>
      <span v-else-if="tile.stalled" class="tag warn">无画面</span>
      <span v-if="recording" class="tag rec">录制中</span>
    </div>
    <div v-if="tile.stats && !compact" class="info">{{ tile.stats }}</div>
    <div v-if="!tile.local && !compact" class="tile-tools">
      <button type="button" class="icon-btn" :title="tile.paused ? '继续接收' : '暂停接收'" @click="$emit('pause')">
        <Icon :name="tile.paused ? 'play' : 'pause'" :size="16" />
      </button>
      <select class="quality" title="清晰度" :value="tile.quality" @change="$emit('quality', $event.target.value)">
        <option value="auto">自适应</option>
        <option value="forward">原画</option>
        <option value="mid">800k</option>
        <option value="low">300k</option>
        <option value="tl0">基础层</option>
      </select>
      <button v-if="can('record')" type="button" class="icon-btn" :class="{ on: recording }" :title="recording ? '停止录制' : '录制此画面'" @click="$emit('record')">
        <Icon name="record" :size="16" />
      </button>
      <button type="button" class="icon-btn" title="快照" @click="$emit('snapshot')">
        <Icon name="camera" :size="16" />
      </button>
      <button type="button" class="icon-btn" :class="{ on: pinned }" :title="pinned ? '取消固定' : '固定为主画面'" @click="$emit('pin')">
        <Icon name="pin" :size="16" />
      </button>
      <button type="button" class="icon-btn" title="全屏" @click="fullscreen">
        <Icon name="expand" :size="16" />
      </button>
    </div>
  </article>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { can, session } from '../composables/useSession'
import Icon from './Icon.vue'

const props = defineProps({
  tile: { type: Object, required: true },
  pinned: Boolean,
  stage: Boolean,
  /** Small strip tile: hides the tool bar and stats. */
  compact: Boolean,
  recording: Boolean,
  /** Cinema stage: mute element audio; CinemaAudioBus plays each remote audio track (movie + mics). */
  forceMuted: Boolean
})
defineEmits(['pause', 'quality', 'record', 'snapshot', 'pin'])

const el = ref(null)
// Depend on tile.rev / tracks: MediaStream.addTrack does not change the stream
// reference, so a stream-only computed stays stale and the avatar covers real video
// (e.g. name "xn1" shows a big "x" while inbound stats still update).
/** Server-side mute flag of a receiver track ('trackMuted'), so a muted feed does not freeze on screen. */
function mutedByPeer(track) {
  const info = (props.tile.tracks || []).find(i => i.track === track)
  return !!(info && info.muted)
}
const hasVideo = computed(() => {
  void props.tile.rev
  void props.tile.tracks
  // Inbound video stopped arriving: keep the avatar instead of the frozen last frame.
  if (props.tile.stalled) {
    return false
  }
  const stream = props.tile.stream
  if (!stream) {
    return false
  }
  return stream.getVideoTracks().some(t => t.readyState !== 'ended' && t.enabled && !mutedByPeer(t))
})
const initial = computed(() => {
  const raw = (props.tile.label || '?').replace(/^我（[^）]+）/, '我')
  return raw.slice(0, 1).toUpperCase()
})
const hue = computed(() => {
  const key = props.tile.peerId || props.tile.label || ''
  let h = 0
  for (const ch of key) {
    h = (h * 31 + ch.charCodeAt(0)) >>> 0
  }
  return Math.round((h * 137.508) % 360)
})
const isScreen = computed(() => (props.tile.tracks || []).some(t => t.source && String(t.source).startsWith('screen')))
const mirrored = computed(() => props.tile.local && !isScreen.value)
const micOff = computed(() => {
  void props.tile.rev
  if (props.tile.local) {
    return !session.micOn
  }
  const stream = props.tile.stream
  return !stream || !stream.getAudioTracks().some(t => t.readyState !== 'ended')
})

const hearOriginal = computed(() => {
  void session.playbackRev
  void props.tile.rev
  return !props.tile.local && (session.cinema.active || !session.translation[props.tile.peerId])
})
const isCinemaTile = computed(() => {
  void props.tile.rev
  const id = props.tile.streamId || ''
  return id === 'local-cinema' || String(id).endsWith('-cinema')
    || (props.tile.tracks || []).some(t => t.source && String(t.source).startsWith('cinema'))
})

function bind() {
  const node = el.value
  if (!node) {
    return
  }
  const stream = props.tile.stream
  const original = hearOriginal.value
  const audioOnly = !!(stream
    && stream.getAudioTracks().some(t => t.readyState !== 'ended')
    && !stream.getVideoTracks().some(t => t.readyState !== 'ended'))
  // 有画面时原声走这个 video。纯音频（SIP）由 RemoteAudioBus 播放，避免 video 把没画面的流静音。
  let attached = stream || null
  if (stream && !original) {
    attached = props.tile.local
      ? stream
      : new MediaStream(stream.getVideoTracks().filter(t => t.readyState !== 'ended'))
  }
  node.srcObject = null
  node.srcObject = attached
  const cinemaPaused = !!(session.cinema.active && session.cinema.paused && isCinemaTile.value)
  node.muted = !original || audioOnly || cinemaPaused
  node.volume = original && !cinemaPaused ? 1 : 0
  if (cinemaPaused) {
    node.pause()
  }
  else {
    const play = node.play()
    if (play && typeof play.catch === 'function') {
      play.catch(() => {})
    }
  }
  const speaker = session.settings.speakerId
  if (original && speaker && node.setSinkId) {
    node.setSinkId(speaker).catch(() => {})
  }
}

function syncCinemaPause() {
  const node = el.value
  if (!node || !isCinemaTile.value) {
    return
  }
  if (session.cinema.active && session.cinema.paused) {
    node.pause()
    node.muted = true
    node.volume = 0
  }
  else {
    bind()
  }
}

onMounted(bind)
watch(() => props.tile.rev, bind)
watch(() => props.tile.stream, bind)
watch(hasVideo, bind)
watch(hearOriginal, bind)
watch(() => session.cinema.paused, syncCinemaPause)
watch(() => session.playbackRev, syncCinemaPause)

function fullscreen() {
  const node = el.value && el.value.parentElement
  if (node && node.requestFullscreen) {
    node.requestFullscreen().catch(() => {})
  }
}
</script>
