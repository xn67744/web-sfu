<template>
  <!--
    Plays every remote audio track on its own <audio> element.
    Do not rely on <video> for WebRTC audio: Chromium often keeps only one video's
    audio audible when many tiles are mounted (grid / cinema / speaker).
  -->
  <div class="remote-audio-bus" aria-hidden="true">
    <audio
      v-for="item in items"
      :key="item.key"
      :ref="el => bind(el, item)"
      autoplay
      playsinline
    ></audio>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, shallowRef, watch } from 'vue'
import { remoteAudioSources, session } from '../composables/useSession'

const items = computed(() => remoteAudioSources())
const bound = shallowRef(new Map())

function bind(el, item) {
  if (!el || !item) {
    return
  }
  const prev = bound.value.get(item.key)
  if (prev && prev !== el) {
    prev.srcObject = null
  }
  bound.value.set(item.key, el)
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

watch(() => session.settings.speakerId, () => {
  for (const el of bound.value.values()) {
    if (el && session.settings.speakerId && el.setSinkId) {
      el.setSinkId(session.settings.speakerId).catch(() => {})
    }
  }
})

watch(items, (next) => {
  const keys = new Set(next.map(i => i.key))
  for (const [key, el] of [...bound.value.entries()]) {
    if (!keys.has(key)) {
      if (el) {
        el.srcObject = null
        el.pause()
      }
      bound.value.delete(key)
    }
  }
  for (const el of bound.value.values()) {
    if (!el) {
      continue
    }
    el.muted = false
    const p = el.play()
    if (p && p.catch) {
      p.catch(() => {})
    }
  }
}, { flush: 'post' })

onBeforeUnmount(() => {
  for (const el of bound.value.values()) {
    if (el) {
      el.srcObject = null
    }
  }
  bound.value.clear()
})

defineExpose({
  resume() {
    for (const el of bound.value.values()) {
      if (!el) {
        continue
      }
      el.muted = false
      const p = el.play()
      if (p && p.catch) {
        p.catch(() => {})
      }
    }
  }
})
</script>
