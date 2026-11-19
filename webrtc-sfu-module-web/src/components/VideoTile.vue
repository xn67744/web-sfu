<template>
  <article class="tile" :class="{ speaking: tile.speaking, local: tile.local, pinned: pinned, stage }">
    <!-- Always muted: remote mic/movie audio is played by RemoteAudioBus (multi-mic). -->
    <video ref="el" autoplay playsinline muted></video>
    <div v-if="!hasVideo" class="avatar">{{ initial }}</div>
    <div class="label">
      <span v-if="tile.speaking" class="dot"></span>
      {{ tile.label }}
      <span v-if="tile.paused" class="flag">已暂停</span>
    </div>
    <div v-if="tile.stats" class="info">{{ tile.stats }}</div>
    <div v-if="!tile.local" class="bar">
      <button type="button" @click="$emit('pause')">{{ tile.paused ? '继续' : '暂停' }}</button>
      <select :value="tile.quality" @change="$emit('quality', $event.target.value)">
        <option value="auto">自适应</option>
        <option value="forward">原画转发</option>
        <option value="mid">转码 800k</option>
        <option value="low">转码 300k</option>
        <option value="tl0">仅基础层</option>
      </select>
      <button type="button" :disabled="!can('record')" @click="$emit('record')">{{ recording ? '停止录制' : '录制' }}</button>
      <button type="button" @click="$emit('snapshot')">快照</button>
      <button type="button" @click="$emit('pin')">{{ pinned ? '取消固定' : '固定' }}</button>
      <button type="button" @click="fullscreen">全屏</button>
    </div>
  </article>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { can, session } from '../composables/useSession'

const props = defineProps({
  tile: { type: Object, required: true },
  pinned: Boolean,
  stage: Boolean,
  recording: Boolean,
  /** Cinema stage: mute element audio; CinemaAudioBus plays each remote audio track (movie + mics). */
  forceMuted: Boolean
})
defineEmits(['pause', 'quality', 'record', 'snapshot', 'pin'])

const el = ref(null)
// Depend on tile.rev / tracks: MediaStream.addTrack does not change the stream
// reference, so a stream-only computed stays stale and the avatar covers real video
// (e.g. name "xn1" shows a big "x" while inbound stats still update).
const hasVideo = computed(() => {
  void props.tile.rev
  void props.tile.tracks
  const stream = props.tile.stream
  if (!stream) {
    return false
  }
  return stream.getVideoTracks().some(t => t.readyState !== 'ended' && t.enabled)
})
const initial = computed(() => {
  const raw = (props.tile.label || '?').replace(/^我（[^）]+）/, '我')
  return raw.slice(0, 1).toUpperCase()
})

const hearOriginal = computed(() => {
  void session.playbackRev
  void props.tile.rev
  return !props.tile.local && !session.translation[props.tile.peerId]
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
  node.muted = !original || audioOnly
  node.volume = original ? 1 : 0
  const play = node.play()
  if (play && typeof play.catch === 'function') {
    play.catch(() => {})
  }
  const speaker = session.settings.speakerId
  if (original && speaker && node.setSinkId) {
    node.setSinkId(speaker).catch(() => {})
  }
}

onMounted(bind)
watch(() => props.tile.rev, bind)
watch(() => props.tile.stream, bind)
watch(hasVideo, bind)
watch(hearOriginal, bind)

function fullscreen() {
  const node = el.value && el.value.parentElement
  if (node && node.requestFullscreen) {
    node.requestFullscreen().catch(() => {})
  }
}
</script>
