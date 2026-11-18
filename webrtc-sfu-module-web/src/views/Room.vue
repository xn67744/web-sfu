<template>
  <div class="room" :class="{ cinema: cinemaActive }">
    <header class="topbar">
      <div class="brand-lockup">
        <span class="brand">MTI SFU</span>
        <strong>{{ session.roomId }}</strong>
        <button type="button" class="ghost" @click="copyLink">{{ copied ? '已复制' : '复制链接' }}</button>
        <span v-if="cinemaActive" class="cinema-badge">影院模式</span>
      </div>
      <span class="status" :class="session.statusKind">{{ session.status }}</span>
      <div class="top-actions">
        <button type="button" :class="{ on: session.settings.layout === 'grid' }" @click="setLayout('grid')">宫格</button>
        <button type="button" :class="{ on: session.settings.layout === 'speaker' }" @click="setLayout('speaker')">演讲者</button>
        <button
          type="button"
          :class="{ on: cinemaActive }"
          :disabled="!cinemaActive && !canStartCinema()"
          @click="run(toggleCinema)"
        >影院</button>
        <button type="button" class="danger" @click="exit">离开</button>
      </div>
    </header>

    <div
      class="room-body"
      :class="{
        cinema: cinemaActive,
        collapsed: cinemaActive && session.cinema.panelCollapsed
      }"
    >
      <section class="stage-wrap">
        <!-- 影院：主画面为电影 -->
        <div v-if="cinemaActive" class="cinema-stage">
          <DocumentStage v-if="session.cinema.playSource === 'doc'" />
          <VideoTile
            v-else-if="cinemaStage"
            :tile="cinemaStage"
            stage
            :pinned="session.pinnedId === cinemaStage.streamId"
            :recording="!!session.recordingPeers[cinemaStage.peerId]"
            @pause="run(() => togglePause(cinemaStage))"
            @quality="q => run(() => setTileQuality(cinemaStage, q))"
            @record="run(() => toggleTileRecord(cinemaStage))"
            @snapshot="run(() => takeSnapshot(cinemaStage))"
            @pin="togglePin(cinemaStage.streamId)"
          />
          <div v-else class="cinema-empty">
            <p v-if="isCinemaHost()">从下方选择本地文件、网络流或阅读文档</p>
            <p v-else>等待房主播放电影或阅读文档</p>
            <p class="hint">房主是最早进入房间的人，播放和朗读按钮只在房主这一页</p>
          </div>
          <!-- 成员条：必须挂载 VideoTile 才能稳定播放远端麦克风（与宫格模式同一路径） -->
          <div v-if="cinemaMembers.length" class="cinema-voice-strip" data-cinema-voice>
            <VideoTile
              v-for="tile in cinemaMembers"
              :key="tile.streamId"
              :tile="tile"
              :pinned="session.pinnedId === tile.streamId"
              :recording="!!session.recordingPeers[tile.peerId]"
              @pause="run(() => togglePause(tile))"
              @quality="q => run(() => setTileQuality(tile, q))"
              @record="run(() => toggleTileRecord(tile))"
              @snapshot="run(() => takeSnapshot(tile))"
              @pin="togglePin(tile.streamId)"
            />
          </div>
          <p v-else class="cinema-voice-hint">暂无远端语音画面（请确认对方已开麦，且本页已刷新到最新前端）</p>
          <div v-if="isCinemaHost()" class="cinema-host-bar">
            <div class="cinema-play-modes">
              <button type="button" :class="{ on: playMode === 'file' }" @click="playMode = 'file'">本地文件</button>
              <button type="button" :class="{ on: playMode === 'stream' }" @click="playMode = 'stream'">网络流</button>
              <button type="button" :class="{ on: playMode === 'doc' }" @click="playMode = 'doc'">阅读文档</button>
            </div>
            <div v-if="playMode === 'file'" class="cinema-play-row">
              <input
                ref="fileInput"
                type="file"
                accept="video/*,.mp4,.webm,.mkv,.mov"
                class="cinema-file"
                @change="onPickFile"
              >
              <span class="cinema-file-name">{{ pickedFileName || '未选择文件' }}</span>
              <button type="button" class="primary" :disabled="!pickedFile" @click="run(playLocalFile)">播放</button>
            </div>
            <div v-else-if="playMode === 'stream'" class="cinema-play-row">
              <input
                v-model="movieUrl"
                placeholder="推荐 http(s)://…flv 或 .m3u8、rtsp://；纯 RTMP 可能不被支持"
                @keydown.enter.prevent="run(playStream)"
              >
              <button type="button" class="primary" @click="run(playStream)">播放</button>
            </div>
            <div v-else class="cinema-play-row">
              <input
                ref="docInput"
                type="file"
                accept=".txt,.docx,text/plain,application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                class="cinema-file"
                @change="onPickDoc"
              >
              <span class="cinema-file-name">{{ docFileName || '未选择文档' }}</span>
              <button type="button" class="primary" :disabled="!docFile || docBusy" @click="run(readDocument)">
                {{ docBusy ? '合成中…' : '开始朗读' }}
              </button>
            </div>
            <div class="cinema-play-row">
              <button
                type="button"
                :disabled="!session.cinema.playSource"
                @click="run(stopMovie)"
              >停止</button>
              <button type="button" class="danger" @click="run(exitCinemaMode)">结束影院</button>
              <span v-if="session.cinema.movieName" class="meta">正在播：{{ session.cinema.movieName }}</span>
            </div>
          </div>
        </div>

        <!-- 普通演讲者模式主画面 -->
        <div v-else-if="session.settings.layout === 'speaker' && stage" class="speaker">
          <VideoTile
            :tile="stage"
            stage
            :pinned="session.pinnedId === stage.streamId"
            :recording="!!session.recordingPeers[stage.peerId]"
            @pause="run(() => togglePause(stage))"
            @quality="q => run(() => setTileQuality(stage, q))"
            @record="run(() => toggleTileRecord(stage))"
            @snapshot="run(() => takeSnapshot(stage))"
            @pin="togglePin(stage.streamId)"
          />
        </div>

        <div
          v-if="!cinemaActive"
          class="grid"
          :class="{ film: session.settings.layout === 'speaker' }"
        >
          <VideoTile
            v-for="tile in shownTiles"
            :key="tile.streamId"
            :tile="tile"
            :pinned="session.pinnedId === tile.streamId"
            :recording="!!session.recordingPeers[tile.peerId]"
            @pause="run(() => togglePause(tile))"
            @quality="q => run(() => setTileQuality(tile, q))"
            @record="run(() => toggleTileRecord(tile))"
            @snapshot="run(() => takeSnapshot(tile))"
            @pin="togglePin(tile.streamId)"
          />
          <div v-if="!session.tiles.length" class="empty">还没有画面。打开摄像头，或等其他人加入。</div>
        </div>
      </section>

      <!-- 影院：右侧成员列表 1/5，可收起 -->
      <aside v-if="cinemaActive" class="cinema-rail" :class="{ collapsed: session.cinema.panelCollapsed }">
        <button
          type="button"
          class="cinema-collapse"
          :title="session.cinema.panelCollapsed ? '展开成员' : '收起成员'"
          @click="setCinemaPanelCollapsed(!session.cinema.panelCollapsed)"
        >{{ session.cinema.panelCollapsed ? '◀' : '▶' }}</button>
        <div v-show="!session.cinema.panelCollapsed" class="cinema-rail-body">
          <header class="cinema-rail-head">
            <strong>成员 {{ people.length }}</strong>
            <span class="meta">语音共享</span>
          </header>
          <div
            v-for="p in people"
            :key="p.peerId"
            class="cinema-person"
            :class="{ speaking: p.peerId === session.activeSpeaker, host: session.cinema.active && p.peerId === cinemaHostPeerId() }"
          >
            <div class="avatar-sm">{{ avatarLetter(p) }}</div>
            <div class="cinema-person-info">
              <strong>{{ personLabel(p) }}</strong>
              <div class="meta">
                <template v-if="session.cinema.active && p.peerId === cinemaHostPeerId()">房主</template>
                <template v-else-if="p.kind === 'SIP' || p.kind === 'INGEST'">{{ p.kind }}</template>
                <template v-else>观众</template>
                <template v-if="peerHasAudio(p.peerId)"> · 开麦</template>
                <template v-else> · 未开麦</template>
                <template v-if="p.peerId === session.activeSpeaker"> · 发言中</template>
              </div>
            </div>
          </div>
        </div>
      </aside>

      <aside v-else class="side" :class="{ open: panel }">
        <div class="tabs">
          <button type="button" :class="{ on: tab === 'people' }" @click="tab = 'people'">成员 {{ session.peers.length }}</button>
          <button type="button" :class="{ on: tab === 'chat' }" @click="tab = 'chat'">消息</button>
          <button type="button" :class="{ on: tab === 'more' }" @click="tab = 'more'">更多</button>
        </div>

        <div v-show="tab === 'people'" class="pane">
          <div v-for="p in session.peers" :key="p.peerId" class="person" :class="{ speaking: p.peerId === session.activeSpeaker }">
            <div>
              <strong>{{ p.peerId === session.peerId ? '★ ' : '' }}{{ p.name || p.peerId }}</strong>
              <div class="meta">{{ p.kind }}<template v-if="p.tracks && p.tracks.length"> · {{ p.tracks.map(t => t.source || t.kind).join('、') }}</template></div>
            </div>
            <label v-if="session.features.translation && p.peerId !== session.peerId && p.kind !== 'INGEST'" class="translate">
              <select :value="(session.translation[p.peerId] && session.translation[p.peerId].sourceLang) || ''" @change="onTranslate(p.peerId, $event.target.value)">
                <option value="">原声</option>
                <option value="zh">对方说中文，听英文</option>
                <option value="en">对方说英文，听中文</option>
              </select>
              <span v-if="session.translation[p.peerId]" class="caption">只播放译文<template v-if="session.translation[p.peerId].caption"> · {{ session.translation[p.peerId].caption }}</template></span>
            </label>
            <button v-if="p.kind === 'SIP'" type="button" @click="run(() => sipHangup(p.peerId))">挂断</button>
            <button v-else-if="p.kind === 'INGEST'" type="button" @click="run(() => stopIngest(p.peerId))">停止</button>
            <button v-else-if="can('admin') && p.peerId !== session.peerId" type="button" @click="run(() => kick(p.peerId))">移出</button>
          </div>
        </div>

        <div v-show="tab === 'chat'" class="pane chat">
          <div ref="log" class="log">
            <p v-for="m in session.messages" :key="m.id" :class="{ sys: m.system }">{{ m.text }}</p>
          </div>
          <form class="composer" @submit.prevent="send">
            <input v-model="draft" maxlength="500" placeholder="发送到房间，回车发送">
            <button class="primary" type="submit">发送</button>
          </form>
        </div>

        <div v-show="tab === 'more'" class="pane more">
          <section v-if="can('ingest') && session.features.ingest">
            <h2>接入外部流</h2>
            <div class="row">
              <input v-model="ingestUrl" placeholder="http(s) FLV/HLS、rtsp://，或 media 目录文件名">
              <button type="button" @click="run(() => startIngest(ingestUrl))">接入</button>
            </div>
          </section>
          <section v-if="can('publish') && session.features.sip">
            <h2>SIP 呼叫</h2>
            <div class="row">
              <input v-model="sipNumber" placeholder="号码，如 1001 或 sip:1001@host">
              <select v-model="sipFollow">
                <option value="me">发送我的画面</option>
                <option value="speaker">发送发言人</option>
              </select>
              <button type="button" @click="run(() => sipCall(sipNumber, sipFollow))">呼叫</button>
            </div>
          </section>
          <section>
            <h2>本机设备</h2>
            <label>摄像头
              <select :value="session.settings.cameraId" @change="run(() => setCamera($event.target.value))">
                <option value="">系统默认</option>
                <option v-for="d in session.devices.cameras" :key="d.deviceId" :value="d.deviceId">{{ d.label || '摄像头' }}</option>
              </select>
            </label>
            <label>麦克风
              <select :value="session.settings.micId" @change="run(() => setMic($event.target.value))">
                <option value="">系统默认</option>
                <option v-for="d in session.devices.mics" :key="d.deviceId" :value="d.deviceId">{{ d.label || '麦克风' }}</option>
              </select>
            </label>
            <label>扬声器
              <select :value="session.settings.speakerId" @change="setSpeaker($event.target.value)">
                <option value="">系统默认</option>
                <option v-for="d in session.devices.speakers" :key="d.deviceId" :value="d.deviceId">{{ d.label || '扬声器' }}</option>
              </select>
            </label>
            <label>码率上限
              <select :value="session.settings.maxBitrateKbps" @change="run(() => setBitrate(Number($event.target.value)))">
                <option :value="2500">2.5 Mbps</option>
                <option :value="1200">1.2 Mbps</option>
                <option :value="600">600 kbps</option>
              </select>
            </label>
          </section>
          <section>
            <h2>统计</h2>
            <button type="button" @click="run(loadStats)">刷新</button>
            <pre v-if="session.statsText">{{ session.statsText }}</pre>
          </section>
          <section v-if="session.snapshot">
            <h2>快照</h2>
            <img :src="session.snapshot" alt="快照" @click="clearSnapshot">
          </section>
        </div>
      </aside>
    </div>

    <!-- 所有远端麦克风/电影声：每路独立 <audio>，避免多路 <video> 只放出一个人 -->
    <RemoteAudioBus ref="remoteAudio" />

    <footer class="controls">
      <button type="button" :class="{ on: session.micOn }" @click="run(toggleMic)">{{ session.micOn ? '麦克风开' : '麦克风关' }}</button>
      <button type="button" :class="{ on: session.camOn }" @click="run(toggleCam)">{{ session.camOn ? '摄像头开' : '摄像头关' }}</button>
      <button
        type="button"
        :class="{ on: session.settings.backgroundEffect !== 'off' }"
        :disabled="!session.camOn || session.blurBusy"
        @click="run(cycleBackgroundEffect)"
      >{{ backgroundEffectLabel() }}</button>
      <button type="button" :class="{ on: session.screenOn }" @click="run(toggleScreen)">{{ session.screenOn ? '停止共享' : '共享屏幕' }}</button>
      <button v-if="can('record')" type="button" :class="{ on: session.recording }" @click="run(toggleRoomRecord)">{{ session.recording ? '停止录制' : '录制房间' }}</button>
      <button
        v-if="cinemaActive"
        type="button"
        class="ghost"
        @click="setCinemaPanelCollapsed(!session.cinema.panelCollapsed)"
      >{{ session.cinema.panelCollapsed ? '展开成员' : '收起成员' }}</button>
      <button v-else type="button" class="ghost panel-toggle" @click="panel = !panel">{{ panel ? '隐藏侧栏' : '成员 / 消息' }}</button>
    </footer>

    <p v-if="session.error" class="toast" @click="dismissError">{{ session.error }}</p>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import RemoteAudioBus from '../components/RemoteAudioBus.vue'
import DocumentStage from '../components/DocumentStage.vue'
import VideoTile from '../components/VideoTile.vue'
import {
  can,
  canStartCinema,
  cinemaHostPeerId,
  cinemaMemberTiles,
  cinemaStageTile,
  peerHasAudio,
  clearSnapshot,
  dismissError,
  enterCinemaMode,
  exitCinemaMode,
  isCinemaHost,
  kick,
  leave,
  loadStats,
  reportError,
  sendChat,
  session,
  setBitrate,
  setCamera,
  setCinemaPanelCollapsed,
  setLayout,
  setMic,
  setSpeaker,
  setTileQuality,
  setTranslation,
  sipCall,
  sipHangup,
  stageTile,
  startCinemaDocument,
  startCinemaLocalFile,
  startCinemaStream,
  startIngest,
  stopCinemaMovie,
  stopIngest,
  takeSnapshot,
  backgroundEffectLabel,
  cycleBackgroundEffect,
  toggleCam,
  toggleMic,
  togglePause,
  togglePin,
  toggleRoomRecord,
  toggleScreen,
  toggleTileRecord
} from '../composables/useSession'

const router = useRouter()
const tab = ref('people')
const panel = ref(true)
const draft = ref('')
const ingestUrl = ref('')
const movieUrl = ref('')
const playMode = ref('file')
const pickedFile = ref(null)
const pickedFileName = ref('')
const fileInput = ref(null)
const docFile = ref(null)
const docFileName = ref('')
const docInput = ref(null)
const docBusy = computed(() => session.cinema.docStatus === '正在合成语音…')
const remoteAudio = ref(null)
const sipNumber = ref('')
const sipFollow = ref('me')
const copied = ref(false)
const log = ref(null)

const cinemaActive = computed(() => !!session.cinema.active)
const stage = computed(() => session.settings.layout === 'speaker' ? stageTile() : null)
const cinemaStage = computed(() => cinemaActive.value ? cinemaStageTile() : null)
const cinemaMembers = computed(() => cinemaActive.value ? cinemaMemberTiles() : [])

const shownTiles = computed(() => {
  if (session.settings.layout !== 'speaker' || !stage.value) {
    return session.tiles
  }
  return session.tiles.filter(t => t.streamId !== stage.value.streamId)
})
const people = computed(() =>
  session.peers.filter(p => p.kind !== 'INGEST')
)

watch(() => session.cinema.movieUrl, v => {
  if (v && !movieUrl.value) {
    movieUrl.value = v
  }
})

watch(() => session.messages.length, async () => {
  await nextTick()
  if (log.value) {
    log.value.scrollTop = log.value.scrollHeight
  }
})

function onTranslate(peerId, sourceLang) {
  run(() => setTranslation(peerId, sourceLang))
}

function run(fn) {
  if (remoteAudio.value && remoteAudio.value.resume) {
    remoteAudio.value.resume()
  }
  Promise.resolve().then(fn).catch(reportError)
}

function personLabel(p) {
  const name = p.name || p.peerId
  return p.peerId === session.peerId ? '★ ' + name : name
}

function avatarLetter(p) {
  const name = (p.name || p.peerId || '?').trim()
  return name.slice(0, 1).toUpperCase()
}

async function toggleCinema() {
  if (cinemaActive.value) {
    if (isCinemaHost()) {
      await exitCinemaMode()
    }
    else {
      throw new Error('只有房主可以结束影院模式')
    }
    return
  }
  await enterCinemaMode()
}

function onPickFile(e) {
  const file = e.target.files && e.target.files[0]
  pickedFile.value = file || null
  pickedFileName.value = file ? file.name : ''
}

function onPickDoc(e) {
  const file = e.target.files && e.target.files[0]
  docFile.value = file || null
  docFileName.value = file ? file.name : ''
}

async function readDocument() {
  if (!docFile.value) {
    throw new Error('请先选择 Word 或 txt 文件')
  }
  await startCinemaDocument(docFile.value)
}

async function playLocalFile() {
  if (!pickedFile.value) {
    throw new Error('请先选择本地视频文件')
  }
  await startCinemaLocalFile(pickedFile.value)
}

async function playStream() {
  await startCinemaStream(movieUrl.value)
}

async function stopMovie() {
  await stopCinemaMovie()
  if (fileInput.value) {
    fileInput.value.value = ''
  }
  pickedFile.value = null
  pickedFileName.value = ''
}

async function send() {
  const text = draft.value
  draft.value = ''
  try {
    await sendChat(text)
  }
  catch (e) {
    draft.value = text
    reportError(e)
  }
}

async function copyLink() {
  const base = import.meta.env.BASE_URL || '/'
  const url = location.origin + base.replace(/\/?$/, '/') + '?room=' + encodeURIComponent(session.roomId)
  try {
    await navigator.clipboard.writeText(url)
    copied.value = true
    setTimeout(() => { copied.value = false }, 1500)
  }
  catch (e) {
    reportError(e)
  }
}

async function exit() {
  if (cinemaActive.value && isCinemaHost()) {
    try {
      await exitCinemaMode()
    }
    catch (e) {
      // still leave
    }
  }
  await leave()
  router.push({ name: 'lobby', query: { room: session.settings.room } })
}

function onKey(e) {
  if (e.target && (e.target.tagName === 'INPUT' || e.target.tagName === 'TEXTAREA' || e.target.tagName === 'SELECT')) {
    return
  }
  if (e.key === 'm' || e.key === 'M') {
    run(toggleMic)
  }
  else if (e.key === 'v' || e.key === 'V') {
    run(toggleCam)
  }
}

onMounted(() => window.addEventListener('keydown', onKey))
onBeforeUnmount(() => window.removeEventListener('keydown', onKey))
</script>
