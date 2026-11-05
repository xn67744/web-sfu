<template>
  <!--
    Fallback: one real <audio> per remote audio track (not display:none / 0×0).
    Chromium often refuses to play WebRTC audio through Web Audio alone or zero-size videos.
  -->
  <div class="cinema-audio-bus">
    <audio
      v-for="item in items"
      :key="item.key"
      :ref="el => bind(el, item)"
      autoplay
      controls
      playsinline
    ></audio>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import { cinemaMemberTiles, session } from '../composables/useSession'

const items = computed(() => {
  const out = []
  for (const tile of cinemaMemberTiles()) {
    if (tile.local || !tile.stream) {
      continue
    }
    const audios = tile.stream.getAudioTracks().filter(t => t.readyState !== 'ended' && t.enabled)
    if (!audios.length) {
      continue
    }
    // One MediaStream with only audio tracks — avoids "video element plays a single audio track" issues
    // when the peer also has cinema/camera on the same SFU streamId.
    out.push({
      key: tile.streamId + ':' + tile.rev + ':' + audios.map(a => a.id).join(','),
      stream: new MediaStream(audios)
    })
  }
  void session.cinema.active
  return out
})

function bind(el, item) {
  if (!el || !item) {
    return
  }
  if (el.srcObject !== item.stream) {
    el.srcObject = item.stream
  }
  el.muted = false
  el.volume = 1
  const p = el.play()
  if (p && p.catch) {
    p.catch(() => {})
  }
  if (session.settings.speakerId && el.setSinkId) {
    el.setSinkId(session.settings.speakerId).catch(() => {})
  }
}

defineExpose({
  resume() {
    // no-op; play() is attempted on bind / user click via parent run()
  }
})
</script>
