<template>
  <div class="doc-stage" @click="bindAudio">
    <div class="doc-stage-bar">
      <strong>{{ session.cinema.docName || '文档' }}</strong>
      <span>{{ statusLabel }}</span>
    </div>
    <div class="doc-stage-body">
      <span class="doc-read">{{ before }}</span><span
        v-if="current"
        ref="nowEl"
        class="doc-now"
      >{{ current }}</span><span class="doc-rest">{{ after }}</span>
    </div>
    <audio ref="audio" autoplay playsinline />
  </div>
</template>

<script setup>
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { isCinemaHost, session } from '../composables/useSession'

const nowEl = ref(null)
const audio = ref(null)

const text = computed(() => session.cinema.docText || '')
const index = computed(() => {
  const n = session.cinema.docIndex || 0
  return Math.max(0, Math.min(text.value.length, n))
})
const span = computed(() => {
  const n = session.cinema.docLen || 0
  return Math.max(0, Math.min(n, text.value.length - index.value))
})
const before = computed(() => text.value.slice(0, index.value))
const current = computed(() => span.value ? text.value.slice(index.value, index.value + span.value) : '')
const after = computed(() => text.value.slice(index.value + span.value))

const readingStream = computed(() => {
  if (isCinemaHost()) {
    return null
  }
  const host = session.cinema.hostPeerId
  const tile = session.tiles.find(t =>
    !t.local && t.peerId === host && t.stream && (
      (t.streamId && String(t.streamId).endsWith('-cinema'))
      || t.tracks.some(x => x.source && String(x.source).startsWith('cinema'))
    ))
  return tile ? tile.stream : null
})

const statusLabel = computed(() => {
  if (session.cinema.paused) {
    return '已暂停'
  }
  if (session.cinema.docStatus) {
    return session.cinema.docStatus
  }
  if (!isCinemaHost() && !readingStream.value) {
    return '等待房主的朗读语音'
  }
  if (!isCinemaHost()) {
    return '正在听朗读'
  }
  return ''
})

watch(index, async () => {
  await nextTick()
  if (nowEl.value) {
    nowEl.value.scrollIntoView({ block: 'center', inline: 'nearest' })
  }
})

function bindAudio() {
  const node = audio.value
  const stream = readingStream.value
  if (!node) {
    return
  }
  if (!stream) {
    node.srcObject = null
    return
  }
  if (node.srcObject !== stream) {
    node.srcObject = stream
  }
  const paused = !!session.cinema.paused
  node.muted = paused
  node.volume = paused ? 0 : 1
  const speaker = session.settings.speakerId
  if (speaker && node.setSinkId) {
    node.setSinkId(speaker).catch(() => {})
  }
  if (paused) {
    node.pause()
  }
  else {
    node.play().catch(() => {})
  }
}

onMounted(bindAudio)
watch(readingStream, bindAudio)
watch(() => session.settings.speakerId, bindAudio)
watch(() => session.cinema.paused, bindAudio)
watch(() => session.playbackRev, bindAudio)
</script>
