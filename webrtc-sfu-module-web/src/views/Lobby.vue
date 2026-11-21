<template>
  <div class="lobby">
    <header class="lobby-nav">
      <div class="brand-lockup">
        <img class="brand-logo" :src="logoSrc" width="40" height="40" alt="MTI">
        <span class="brand-name">MTI 视频会议</span>
      </div>
      <a class="text-link" href="/demo/index.html">开发者测试页</a>
    </header>

    <main class="lobby-main">
      <section class="lobby-intro">
        <h1>随时开会，<br>一起看片。</h1>
        <p class="sub">基于 SFU 转发的实时音视频房间，浏览器、手机和电话都能加入。</p>
        <ul class="mode-cards">
          <li class="mc-grid">
            <span class="mc-icon"><Icon name="grid" /></span>
            <div><strong>宫格会议</strong><span>所有人等大排列，适合讨论</span></div>
          </li>
          <li class="mc-speaker">
            <span class="mc-icon"><Icon name="speaker" /></span>
            <div><strong>演讲模式</strong><span>主讲人大画面，其他人在侧边</span></div>
          </li>
          <li class="mc-cinema">
            <span class="mc-icon"><Icon name="cinema" /></span>
            <div><strong>影院放映</strong><span>房主放映视频或朗读文档，大家语音共享</span></div>
          </li>
        </ul>
      </section>

      <section class="join-card">
        <div class="preview" :class="{ mirror: session.camOn }">
          <video ref="video" autoplay playsinline muted></video>
          <div v-if="!session.camOn" class="preview-off">
            <span class="avatar-face">{{ initial }}</span>
            <span>摄像头已关闭</span>
          </div>
          <div class="preview-controls">
            <button type="button" class="round" :class="{ off: !session.settings.micOn }" :title="session.settings.micOn ? '关闭麦克风' : '开启麦克风'" @click="toggleMic">
              <Icon :name="session.settings.micOn ? 'mic' : 'mic-off'" />
            </button>
            <button type="button" class="round" :class="{ off: !session.settings.camOn }" :title="session.settings.camOn ? '关闭摄像头' : '开启摄像头'" @click="toggleCam">
              <Icon :name="session.settings.camOn ? 'cam' : 'cam-off'" />
            </button>
            <button
              type="button"
              class="round"
              :class="{ on: session.settings.backgroundEffect !== 'off' }"
              :disabled="!session.settings.camOn || session.blurBusy"
              :title="backgroundEffectLabel()"
              @click="runBlur"
            >
              <Icon name="blur" />
            </button>
          </div>
        </div>

        <form class="fields" @submit.prevent="enter">
          <div class="field-row">
            <label>昵称<input v-model="session.settings.name" maxlength="32" placeholder="你的名字"></label>
            <label>房间号<input v-model="session.settings.room" maxlength="64" placeholder="例如 demo" required></label>
          </div>

          <button type="button" class="disclosure" @click="devicesOpen = !devicesOpen">
            <Icon name="settings" :size="15" />设备与画质
            <Icon name="chevron-right" :size="14" class="chev" :class="{ open: devicesOpen }" />
          </button>
          <div v-if="devicesOpen" class="field-grid">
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
                <option :value="2500">2.5 Mbps · 高清</option>
                <option :value="1200">1.2 Mbps · 标准</option>
                <option :value="600">600 kbps · 省流</option>
              </select>
            </label>
          </div>

          <button type="button" class="disclosure" @click="advanced = !advanced">
            <Icon name="link" :size="15" />连接设置
            <Icon name="chevron-right" :size="14" class="chev" :class="{ open: advanced }" />
          </button>
          <div v-if="advanced" class="field-grid">
            <label>服务器地址
              <input v-model="session.settings.server" placeholder="留空使用当前站点，如 192.168.1.10:8092">
            </label>
            <label>加入令牌
              <input v-model="session.settings.token" placeholder="服务端开启鉴权时填写">
            </label>
          </div>

          <button class="primary join-btn" type="submit" :disabled="session.joining">
            {{ session.joining ? '正在加入…' : '加入房间' }}
          </button>
        </form>
      </section>
    </main>
    <p v-if="session.error" class="toast" @click="dismissError">{{ session.error }}</p>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import Icon from '../components/Icon.vue'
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
const logoSrc = (import.meta.env.BASE_URL || '/').replace(/\/?$/, '/') + 'logo.png'
const devicesOpen = ref(false)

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
