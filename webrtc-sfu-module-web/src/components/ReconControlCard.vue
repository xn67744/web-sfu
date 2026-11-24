<template>
  <section v-if="enabled" class="card recon-card">
    <h3><Icon name="stream" :size="15" />3D 实时重建</h3>
    <div class="row">
      <select v-model="targetPeerId" :disabled="recon.active" title="重建目标画面">
        <option value="">选择画面来源</option>
        <option v-for="p in candidates" :key="p.peerId" :value="p.peerId">
          {{ p.name || p.peerId }}
        </option>
      </select>
      <select v-model="mode" :disabled="recon.active" title="场景模式">
        <option value="phone">手机</option>
        <option value="drone">无人机</option>
      </select>
    </div>
    <div class="row">
      <button
        v-if="!recon.active"
        type="button"
        class="primary"
        :disabled="!canStart || !targetPeerId || recon.starting"
        @click="start"
      >
        {{ recon.starting ? '启动中…' : '开始重建' }}
      </button>
      <button v-else type="button" :disabled="busy" @click="stop">停止</button>
      <button v-if="recon.active" type="button" :disabled="busy" @click="refresh">刷新状态</button>
    </div>
    <p v-if="!canStart" class="hint">仅房主或管理员可以开启 3D 重建。</p>
    <p v-else-if="!candidates.length" class="hint">房间里还没有可作为输入的画面。</p>
    <p v-if="recon.error" class="error">{{ recon.error }}</p>
    <dl v-if="recon.active" class="metrics">
      <div><dt>状态</dt><dd>{{ stateLabel }}</dd></div>
      <div><dt>点数</dt><dd>{{ formatCount(recon.points) }}</dd></div>
      <div><dt>关键帧</dt><dd>{{ recon.keyframes }}</dd></div>
      <div><dt>输入帧率</dt><dd>{{ formatFps(recon.fpsIn) }}</dd></div>
      <div><dt>输出帧率</dt><dd>{{ formatFps(recon.fpsOut) }}</dd></div>
      <div><dt>端到端延迟</dt><dd>{{ recon.latencyMs ? Math.round(recon.latencyMs) + ' ms' : '—' }}</dd></div>
      <div><dt>显存占用</dt><dd>{{ recon.gpuMemMb ? Math.round(recon.gpuMemMb) + ' MB' : '—' }}</dd></div>
      <div><dt>3D 轨</dt><dd>{{ recon.publisher || '等待发布中' }}</dd></div>
    </dl>
  </section>
</template>

<script setup>
import { computed, ref } from 'vue'
import Icon from './Icon.vue'
import {
  can,
  isRoomHost,
  refreshReconstructionStatus,
  reportError,
  session,
  startReconstruction,
  stopReconstruction
} from '../composables/useSession'

const recon = session.reconstruction
const mode = ref('phone')
const targetPeerId = ref('')
const busy = ref(false)

const enabled = computed(() => !!session.features.reconstruction)

/** Publishers that can feed the reconstruction; the sidecar's own 3D peer is excluded. */
const candidates = computed(() => session.peers.filter(p => p.peerId !== session.peerId
  && p.kind !== 'INGEST'
  && p.kind !== 'SIP'
  && !(p.metadata && p.metadata.kind === 'reconstruction')))

/** Mirrors the server rule: host, admin, or anyone while the host seat is vacant. */
const canStart = computed(() => !session.hostPeerId || isRoomHost() || can('admin'))

const STATE_LABEL = {
  starting: '启动中',
  init: '初始化',
  tracking: '跟踪中',
  lost: '跟丢，正在找回',
  relocalizing: '重定位中',
  new_submap: '新建子图',
  error: '出错'
}
const stateLabel = computed(() => STATE_LABEL[recon.state] || recon.state || '—')

function formatCount(value) {
  const n = Number(value) || 0
  if (n >= 1000000) {
    return (n / 1000000).toFixed(2) + 'M'
  }
  if (n >= 1000) {
    return (n / 1000).toFixed(1) + 'k'
  }
  return String(n)
}

function formatFps(value) {
  return value ? value.toFixed(1) + ' fps' : '—'
}

async function start() {
  if (!targetPeerId.value) {
    return
  }
  try {
    await startReconstruction(targetPeerId.value, mode.value)
  }
  catch {
    // startReconstruction already reported the error.
  }
}

async function stop() {
  busy.value = true
  try {
    await stopReconstruction()
  }
  catch (e) {
    reportError(e)
  }
  finally {
    busy.value = false
  }
}

async function refresh() {
  busy.value = true
  try {
    await refreshReconstructionStatus()
  }
  catch (e) {
    reportError(e)
  }
  finally {
    busy.value = false
  }
}
</script>
