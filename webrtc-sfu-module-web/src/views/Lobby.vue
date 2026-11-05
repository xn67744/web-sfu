<template>
  <div class="lobby">
    <div class="lobby-card">
      <header class="lobby-head">
        <div>
          <p class="brand">MTI SFU</p>
          <h1>加入会议</h1>
          <p class="sub">摄像头、麦克风和屏幕会发布到房间，其他人的画面由服务器转发过来。</p>
        </div>
        <a class="text-link" href="/demo/index.html">打开测试页</a>
      </header>

      <div class="lobby-body">
        <div class="preview">
          <video ref="video" autoplay playsinline muted></video>
          <div v-if="!session.camOn" class="avatar big">{{ initial }}</div>
          <div class="preview-tags">
            <span :class="{ off: !session.camOn }">{{ session.camOn ? '摄像头开' : '摄像头关' }}</span>
            <span :class="{ off: !session.micOn }">{{ session.micOn ? '麦克风开' : '麦克风关' }}</span>
          </div>
        </div>

        <form class="fields" @submit.prevent="enter">
          <label>昵称<input v-model="session.settings.name" maxlength="32" placeholder="你的名字"></label>
          <label>房间<input v-model="session.settings.room" maxlength="64" placeholder="demo" required></label>
          <label>摄像头
            <select :value="session.settings.cameraId" @change="onCamera">
              <option value="">系统默认</option>
              <option v-for="d in session.devices.cameras" :key="d.deviceId" :value="d.deviceId">{{ d.label || '摄像头' }}</option>
            </select>
          </label>
          <label>麦克风
            <select :value="session.settings.micId" @change="onMic">
              <option value="">系统默认</option>
              <option v-for="d in session.devices.mics" :key="d.deviceId" :value="d.deviceId">{{ d.label || '麦克风' }}</option>
            </select>
          </label>
          <label>扬声器
            <select :value="session.settings.speakerId" @change="onSpeaker">
              <option value="">系统默认</option>
              <option v-for="d in session.devices.speakers" :key="d.deviceId" :value="d.deviceId">{{ d.label || '扬声器' }}</option>
            </select>
          </label>
          <label>视频码率上限
            <select :value="session.settings.maxBitrateKbps" @change="onBitrate">
              <option :value="2500">2.5 Mbps</option>
              <option :value="1200">1.2 Mbps</option>
              <option :value="600">600 kbps</option>
            </select>
          </label>

          <button type="button" class="ghost" @click="advanced = !advanced">{{ advanced ? '收起连接设置' : '连接设置' }}</button>
          <template v-if="advanced">
            <label>服务器地址
              <input v-model="session.settings.server" placeholder="留空则使用当前站点，例如 192.168.1.10:8092">
            </label>
            <label>加入令牌
              <input v-model="session.settings.token" placeholder="服务端开启鉴权时填写">
            </label>
          </template>

          <div class="join-row">
            <button type="button" :class="{ on: session.settings.camOn }" @click="toggleCam">摄像头</button>
            <button type="button" :class="{ on: session.settings.micOn }" @click="toggleMic">麦克风</button>
            <button
              type="button"
              :class="{ on: session.settings.backgroundEffect !== 'off' }"
              :disabled="!session.settings.camOn || session.blurBusy"
              @click="runBlur"
            >{{ backgroundEffectLabel() }}</button>
            <button class="primary" type="submit" :disabled="session.joining">{{ session.joining ? '正在加入…' : '加入房间' }}</button>
          </div>
        </form>
      </div>
    </div>
    <p v-if="session.error" class="toast" @click="dismissError">{{ session.error }}</p>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  closeUnusedPreview,
  dismissError,
  join,
  openPreview,
  previewStreamOf,
  refreshDevices,
  session,
  setBitrate,
  setCamera,
  setMic,
  setSpeaker,
  backgroundEffectLabel,
  cycleBackgroundEffect,
  toggleCam,
  toggleMic
} from '../composables/useSession'

const route = useRoute()
const router = useRouter()
const video = ref(null)
const advanced = ref(!!(session.settings.server || session.settings.token))

const initial = computed(() => (session.settings.name || '我').slice(0, 1).toUpperCase())

function bindPreview() {
  if (video.value) {
    video.value.srcObject = previewStreamOf()
  }
}

onMounted(async () => {
  if (typeof route.query.room === 'string' && route.query.room) {
    session.settings.room = route.query.room
  }
  if (!session.settings.name) {
    session.settings.name = 'user-' + Math.random().toString(36).slice(2, 6)
  }
  await refreshDevices()
  if (session.settings.camOn || session.settings.micOn) {
    await openPreview()
    bindPreview()
  }
})

watch(() => session.camOn, bindPreview)
watch(() => session.settings.backgroundEffect, bindPreview)
watch(() => session.blurBusy, bindPreview)

async function runBlur() {
  try {
    await cycleBackgroundEffect()
    bindPreview()
  }
  catch (e) {
    // reportError already called inside session helpers when needed
  }
}

onBeforeUnmount(() => closeUnusedPreview())

async function onCamera(e) {
  await setCamera(e.target.value).catch(() => {})
  bindPreview()
}
async function onMic(e) {
  await setMic(e.target.value).catch(() => {})
}
function onSpeaker(e) {
  setSpeaker(e.target.value)
}
async function onBitrate(e) {
  await setBitrate(Number(e.target.value))
}

async function enter() {
  const ok = await join()
  if (ok) {
    router.push({ name: 'room', query: { room: session.roomId } })
  }
}
</script>
