<template>
  <div class="room" :class="['mode-' + mode, { 'side-open': sideOpen }]">
    <header class="topbar">
      <div class="top-left">
        <img class="brand-logo" :src="logoSrc" width="36" height="36" alt="MTI">
        <div class="room-title">
          <div class="room-name">
            <strong>{{ session.roomId }}</strong>
            <button type="button" class="icon-btn subtle" :title="copied ? '已复制' : '复制邀请链接'" @click="copyLink">
              <Icon :name="copied ? 'check' : 'copy'" :size="15" />
            </button>
          </div>
          <div class="room-sub">
            <span class="mode-chip">{{ modeLabel }}</span>
            <span class="status-pill" :class="session.statusKind"><i></i>{{ session.status }}</span>
            <span class="elapsed">{{ elapsed }}</span>
          </div>
        </div>
      </div>

      <nav class="mode-switch" aria-label="布局">
        <button type="button" :class="{ on: mode === 'grid' }" @click="setLayout('grid')">
          <Icon name="grid" :size="16" /><span>宫格</span>
        </button>
        <button type="button" :class="{ on: mode === 'speaker' }" @click="setLayout('speaker')">
          <Icon name="speaker" :size="16" /><span>演讲者</span>
        </button>
        <button
          type="button"
          :class="{ on: cinemaActive }"
          :disabled="!cinemaActive && !canStartCinema()"
          @click="run(toggleCinema)"
        >
          <Icon name="cinema" :size="16" /><span>影院</span>
        </button>
      </nav>

      <div class="top-right">
        <span v-if="session.recording" class="rec-pill"><i></i>录制中</span>
        <button type="button" class="count-btn" title="成员" @click="openSide('people')">
          <Icon name="users" :size="16" /><span>{{ people.length }}</span>
        </button>
      </div>
    </header>

    <div class="room-body">
      <section class="stage-wrap">
        <!-- 共享屏幕时本机不再渲染共享画面（否则会把自己拍进画面，无限镜像），只留这条提示 -->
        <div v-if="session.screenOn" class="screen-banner">
          <Icon name="screen" :size="15" />
          <span>正在共享屏幕，参会者看到的是你的桌面</span>
          <button type="button" @click="run(toggleScreen)">停止共享</button>
        </div>

        <!-- 影院：大银幕 + 观众席 -->
        <div v-if="cinemaActive" class="theater">
          <div class="screen-frame">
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
            <div v-else class="screen-idle">
              <Icon name="cinema" :size="44" />
              <h2>{{ isCinemaHost() ? '选择要放映的内容' : '等待房主开始放映' }}</h2>
              <p>{{ isCinemaHost() ? '在下方控制台选择本地视频、网络流或文档朗读；也可在成员列表把房主交给其他人' : '由房主放映；创建房间的人是默认房主，也可由上一任房主指定' }}</p>
            </div>
          </div>

          <div class="now-playing">
            <span class="np-label" :class="{ paused: session.cinema.paused && session.cinema.playSource }">
              {{ session.cinema.playSource ? (session.cinema.paused ? '已暂停' : '正在放映') : '影院模式' }}
            </span>
            <strong>{{ session.cinema.movieName || (session.cinema.playSource === 'doc' ? '文档朗读' : '暂无节目') }}</strong>
            <span class="np-host"><Icon name="crown" :size="14" />{{ hostName }}</span>
          </div>

          <div v-if="isCinemaHost()" class="console">
            <div class="console-tabs">
              <button type="button" :class="{ on: playMode === 'file' }" @click="playMode = 'file'"><Icon name="file" :size="15" />本地视频</button>
              <button type="button" :class="{ on: playMode === 'stream' }" @click="playMode = 'stream'"><Icon name="link" :size="15" />网络流</button>
              <button type="button" :class="{ on: playMode === 'doc' }" @click="playMode = 'doc'"><Icon name="book" :size="15" />文档朗读</button>
            </div>
            <div class="console-row">
              <template v-if="playMode === 'file'">
                <label class="file-pick">
                  <input ref="fileInput" type="file" accept="video/*,.mp4,.webm,.mkv,.mov" @change="onPickFile">
                  <Icon name="file" :size="16" /><span>{{ pickedFileName || '选择视频文件' }}</span>
                </label>
                <button type="button" class="primary" :disabled="!pickedFile" @click="run(playLocalFile)"><Icon name="play" :size="15" />放映</button>
              </template>
              <template v-else-if="playMode === 'stream'">
                <input
                  v-model="movieUrl"
                  class="grow"
                  placeholder="http(s)://….flv / .m3u8 或 rtsp://"
                  @keydown.enter.prevent="run(playStream)"
                >
                <button type="button" class="primary" @click="run(playStream)"><Icon name="play" :size="15" />放映</button>
              </template>
              <template v-else>
                <label class="file-pick">
                  <input
                    ref="docInput"
                    type="file"
                    accept=".txt,.docx,text/plain,application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                    @change="onPickDoc"
                  >
                  <Icon name="book" :size="16" /><span>{{ docFileName || '选择 Word / txt 文档' }}</span>
                </label>
                <button type="button" class="primary" :disabled="!docFile || docBusy" @click="run(readDocument)">
                  <Icon name="play" :size="15" />{{ docBusy ? '合成中…' : '开始朗读' }}
                </button>
              </template>
              <span class="console-sep"></span>
              <button
                type="button"
                :disabled="!session.cinema.playSource"
                :class="{ on: session.cinema.paused }"
                @click="run(togglePauseCinema)"
              >
                <Icon :name="session.cinema.paused ? 'play' : 'pause'" :size="15" />
                {{ session.cinema.paused ? '继续' : '暂停' }}
              </button>
              <button type="button" :disabled="!session.cinema.playSource" @click="run(stopMovie)"><Icon name="stop" :size="15" />停止</button>
              <button type="button" class="danger" @click="run(exitCinemaMode)">结束影院</button>
            </div>
          </div>

          <div class="audience">
            <span class="audience-label">观众席 · {{ people.length }}</span>
            <div v-if="cinemaMembers.length" class="audience-row" data-cinema-voice>
              <VideoTile
                v-for="tile in cinemaMembers"
                :key="tile.streamId"
                :tile="tile"
                compact
                :pinned="session.pinnedId === tile.streamId"
                :recording="!!session.recordingPeers[tile.peerId]"
                @pin="togglePin(tile.streamId)"
              />
            </div>
            <span v-else class="audience-empty">其他观众开麦后会出现在这里</span>
          </div>
        </div>

        <!-- 演讲者：主讲大画面 + 侧边胶片条 -->
        <div v-else-if="mode === 'speaker'" class="speaker-layout">
          <div class="spotlight">
            <VideoTile
              v-if="stage"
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
            <div v-else class="empty-state">
              <Icon name="speaker" :size="40" />
              <h2>还没有主讲画面</h2>
              <p>打开摄像头或共享屏幕，或等待其他人加入</p>
            </div>
          </div>
          <div v-if="shownTiles.length" class="filmstrip">
            <VideoTile
              v-for="tile in shownTiles"
              :key="tile.streamId"
              :tile="tile"
              compact
              :pinned="session.pinnedId === tile.streamId"
              :recording="!!session.recordingPeers[tile.peerId]"
              @click="togglePin(tile.streamId)"
            />
          </div>
        </div>

        <!-- 宫格：所有人等大，自适应铺满 -->
        <div v-else ref="gallery" class="gallery" :style="galleryStyle">
          <VideoTile
            v-for="tile in session.tiles"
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
          <div v-if="!session.tiles.length" class="empty-state">
            <Icon name="grid" :size="40" />
            <h2>房间里还没有画面</h2>
            <p>打开摄像头，或把邀请链接发给其他人</p>
            <button type="button" class="primary" @click="copyLink"><Icon name="copy" :size="15" />{{ copied ? '已复制' : '复制邀请链接' }}</button>
          </div>
        </div>
      </section>

      <div v-if="sideOpen" class="side-scrim" @click="closeSide"></div>
      <aside class="side" :class="{ open: sideOpen }">
        <header class="side-head">
          <div class="tabs">
            <button type="button" :class="{ on: tab === 'people' }" @click="tab = 'people'">成员<em>{{ people.length }}</em></button>
            <button type="button" :class="{ on: tab === 'chat' }" @click="tab = 'chat'">消息<em v-if="unread">{{ unread }}</em></button>
            <button type="button" :class="{ on: tab === 'more' }" @click="tab = 'more'">设置</button>
          </div>
          <button type="button" class="icon-btn subtle" title="收起" @click="closeSide"><Icon name="close" :size="18" /></button>
        </header>

        <div v-show="tab === 'people'" class="pane">
          <div
            v-for="p in session.peers"
            :key="p.peerId"
            class="person"
            :class="{ speaking: p.peerId === session.activeSpeaker }"
          >
            <div class="person-avatar" :style="{ '--hue': hueOf(p.peerId) }">
              {{ avatarLetter(p) }}
              <i v-if="p.peerId === session.activeSpeaker" class="speaking-dot"></i>
            </div>
            <div class="person-info">
              <strong>{{ p.name || p.peerId }}<span v-if="p.peerId === session.peerId" class="tag">我</span></strong>
              <div class="person-meta">
                <span v-if="p.peerId === session.hostPeerId" class="role host"><Icon name="crown" :size="12" />房主</span>
                <span v-else class="role">{{ roleLabel(p) }}</span>
                <span class="media-state">
                  <Icon :name="peerHasAudio(p.peerId) ? 'mic' : 'mic-off'" :size="13" :class="{ off: !peerHasAudio(p.peerId) }" />
                  <Icon :name="peerHasVideo(p) ? 'cam' : 'cam-off'" :size="13" :class="{ off: !peerHasVideo(p) }" />
                </span>
              </div>
              <label
                v-if="!cinemaActive && session.features.translation && p.peerId !== session.peerId && p.kind !== 'INGEST'"
                class="translate"
              >
                <Icon name="translate" :size="13" />
                <select :value="(session.translation[p.peerId] && session.translation[p.peerId].sourceLang) || ''" @change="onTranslate(p.peerId, $event.target.value)">
                  <option value="">原声</option>
                  <option value="zh">对方说中文，听英文</option>
                  <option value="en">对方说英文，听中文</option>
                </select>
              </label>
              <div v-if="!cinemaActive && session.translation[p.peerId] && session.translation[p.peerId].caption" class="caption">{{ session.translation[p.peerId].caption }}</div>
            </div>
            <button
              v-if="canTransferTo(p)"
              type="button"
              class="mini"
              title="指定为房主"
              @click="run(() => giveHost(p.peerId))"
            >设为房主</button>
            <button v-if="p.kind === 'SIP'" type="button" class="mini danger" @click="run(() => sipHangup(p.peerId))">挂断</button>
            <button v-else-if="p.kind === 'INGEST'" type="button" class="mini" @click="run(() => stopIngest(p.peerId))">停止</button>
            <button v-else-if="can('admin') && p.peerId !== session.peerId" type="button" class="mini" @click="run(() => kick(p.peerId))">移出</button>
          </div>
        </div>

        <div v-show="tab === 'chat'" class="pane chat">
          <div ref="log" class="log">
            <p v-if="!session.messages.length" class="log-empty">还没有消息</p>
            <div v-for="m in session.messages" :key="m.id" class="msg" :class="{ sys: m.system }">{{ m.text }}</div>
          </div>
          <form class="composer" @submit.prevent="send">
            <input v-model="draft" maxlength="500" placeholder="发送消息到房间">
            <button class="primary icon-only" type="submit" title="发送"><Icon name="send" :size="16" /></button>
          </form>
        </div>

        <div v-show="tab === 'more'" class="pane more">
          <section class="card narrow-only">
            <h3><Icon name="more" :size="15" />更多操作</h3>
            <div class="quick-actions">
              <button
                type="button"
                :class="{ on: session.settings.backgroundEffect !== 'off' }"
                :disabled="!session.camOn || session.blurBusy"
                @click="run(cycleBackgroundEffect)"
              ><Icon name="blur" :size="16" />{{ backgroundEffectLabel() }}</button>
              <button type="button" :class="{ on: session.screenOn }" @click="run(toggleScreen)">
                <Icon name="screen" :size="16" />{{ session.screenOn ? '停止共享' : '共享屏幕' }}
              </button>
              <button v-if="can('record')" type="button" :class="{ on: session.recording }" @click="run(toggleRoomRecord)">
                <Icon name="record" :size="16" />{{ session.recording ? '停止录制' : '录制房间' }}
              </button>
            </div>
          </section>
          <ReconControlCard />
          <section class="card">
            <h3><Icon name="settings" :size="15" />本机设备</h3>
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
                <option :value="2500">2.5 Mbps · 高清</option>
                <option :value="1200">1.2 Mbps · 标准</option>
                <option :value="600">600 kbps · 省流</option>
              </select>
            </label>
          </section>
          <section v-if="can('publish') && session.features.sip" class="card">
            <h3><Icon name="phone" :size="15" />SIP 呼叫</h3>
            <input v-model="sipNumber" placeholder="号码，如 1001 或 sip:1001@host">
            <div class="row">
              <select v-model="sipFollow">
                <option value="me">发送我的画面</option>
                <option value="speaker">发送发言人</option>
              </select>
              <button type="button" class="primary" @click="run(() => sipCall(sipNumber, sipFollow))">呼叫</button>
            </div>
          </section>
          <section v-if="can('ingest') && session.features.ingest" class="card">
            <h3><Icon name="stream" :size="15" />接入外部流</h3>
            <div class="row">
              <input v-model="ingestUrl" placeholder="FLV / HLS / rtsp:// 或 media 文件名">
              <button type="button" @click="run(() => startIngest(ingestUrl))">接入</button>
            </div>
          </section>
          <section class="card">
            <h3><Icon name="chart" :size="15" />连接统计</h3>
            <button type="button" @click="run(loadStats)">刷新统计</button>
            <pre v-if="session.statsText">{{ session.statsText }}</pre>
          </section>
          <section v-if="session.snapshot" class="card">
            <h3><Icon name="camera" :size="15" />快照</h3>
            <img :src="session.snapshot" alt="快照" title="点击关闭" @click="clearSnapshot">
          </section>
        </div>
      </aside>
    </div>

    <!-- 所有远端麦克风/电影声：每路独立 <audio>，避免多路 <video> 只放出一个人 -->
    <RemoteAudioBus ref="remoteAudio" />

    <footer class="dock">
      <div class="dock-group">
        <button type="button" class="dock-btn" :class="{ off: !session.micOn }" :title="'麦克风（M）'" @click="run(toggleMic)">
          <span class="dock-icon"><Icon :name="session.micOn ? 'mic' : 'mic-off'" /></span>
          <span class="dock-label">{{ session.micOn ? '静音' : '解除静音' }}</span>
        </button>
        <button
          type="button"
          class="dock-btn"
          :class="{ off: !session.camOn }"
          :disabled="session.screenOn"
          :title="session.screenOn ? '正在共享屏幕，先停止共享再开摄像头' : '摄像头（V）'"
          @click="run(toggleCam)"
        >
          <span class="dock-icon"><Icon :name="session.camOn ? 'cam' : 'cam-off'" /></span>
          <span class="dock-label">{{ session.camOn ? '关闭视频' : '开启视频' }}</span>
        </button>
        <button
          type="button"
          class="dock-btn optional"
          :class="{ on: session.settings.backgroundEffect !== 'off' }"
          :disabled="!session.camOn || session.blurBusy"
          @click="run(cycleBackgroundEffect)"
        >
          <span class="dock-icon"><Icon name="blur" /></span>
          <span class="dock-label">{{ backgroundEffectLabel() }}</span>
        </button>
        <button type="button" class="dock-btn optional" :class="{ on: session.screenOn }" @click="run(toggleScreen)">
          <span class="dock-icon"><Icon name="screen" /></span>
          <span class="dock-label">{{ session.screenOn ? '停止共享' : '共享屏幕' }}</span>
        </button>
        <button v-if="can('record')" type="button" class="dock-btn optional" :class="{ rec: session.recording }" @click="run(toggleRoomRecord)">
          <span class="dock-icon"><Icon name="record" /></span>
          <span class="dock-label">{{ session.recording ? '停止录制' : '录制' }}</span>
        </button>
      </div>
      <div class="dock-group">
        <button type="button" class="dock-btn" :class="{ on: sideOpen && tab === 'people' }" @click="toggleSide('people')">
          <span class="dock-icon"><Icon name="users" /></span>
          <span class="dock-label">成员</span>
        </button>
        <button type="button" class="dock-btn" :class="{ on: sideOpen && tab === 'chat' }" @click="toggleSide('chat')">
          <span class="dock-icon"><Icon name="chat" /><em v-if="unread" class="badge">{{ unread }}</em></span>
          <span class="dock-label">消息</span>
        </button>
        <button type="button" class="dock-btn" :class="{ on: sideOpen && tab === 'more' }" @click="toggleSide('more')">
          <span class="dock-icon"><Icon name="settings" /></span>
          <span class="dock-label">设置</span>
        </button>
      </div>
      <button type="button" class="leave-btn" @click="exit">
        <Icon name="leave" :size="18" /><span>离开</span>
      </button>
    </footer>

    <p v-if="session.error" class="toast" @click="dismissError">{{ session.error }}</p>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import Icon from '../components/Icon.vue'
import RemoteAudioBus from '../components/RemoteAudioBus.vue'
import DocumentStage from '../components/DocumentStage.vue'
import VideoTile from '../components/VideoTile.vue'
import ReconControlCard from '../components/ReconControlCard.vue'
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
  isRoomHost,
  kick,
  leave,
  transferHost,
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
  toggleCinemaPause,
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
  session.peers.filter(p => p.kind !== 'INGEST'
    && !(p.metadata && p.metadata.kind === 'reconstruction'))
)

const mode = computed(() => cinemaActive.value ? 'cinema' : (session.settings.layout === 'speaker' ? 'speaker' : 'grid'))
const MODE_META = {
  grid: { label: '宫格会议' },
  speaker: { label: '演讲模式' },
  cinema: { label: '影院放映' }
}
const modeLabel = computed(() => MODE_META[mode.value].label)
const logoSrc = (import.meta.env.BASE_URL || '/').replace(/\/?$/, '/') + 'logo.png'
const hostName = computed(() => {
  const id = cinemaHostPeerId()
  const p = session.peers.find(x => x.peerId === id)
  const name = p ? (p.name || p.peerId) : (id || '—')
  return '房主 ' + name + (id && id === session.peerId ? '（我）' : '')
})

const narrow = ref(typeof window !== 'undefined' && window.innerWidth <= 760)
const gallery = ref(null)
const galleryBox = ref({ w: 0, h: 0 })
let galleryObserver = null

/** Picks the column count that gives the biggest 16:9 tiles for the current box; scrolls once tiles would get too small. */
const galleryStyle = computed(() => {
  const n = Math.max(1, session.tiles.length)
  const { w, h } = galleryBox.value
  if (!w || !h) {
    return {}
  }
  const gap = narrow.value ? 8 : 12
  const ratios = narrow.value && h > w ? [4 / 3, 1, 3 / 4] : [16 / 9]
  let best = { cols: 1, tw: 0, ratio: ratios[0], area: 0 }
  for (const ratio of ratios) {
    for (let cols = 1; cols <= Math.min(n, 6); cols++) {
      const rows = Math.ceil(n / cols)
      const byW = (w - gap * (cols - 1)) / cols
      const byH = ((h - gap * (rows - 1)) / rows) * ratio
      const tw = Math.min(byW, byH)
      const area = tw * tw / ratio
      if (area > best.area) {
        best = { cols, tw, ratio, area }
      }
    }
  }
  const floor = narrow.value ? 140 : 200
  const tw = Math.floor(Math.max(best.tw, Math.min(floor, (w - gap * (best.cols - 1)) / best.cols)))
  return {
    gridTemplateColumns: `repeat(${best.cols}, ${tw}px)`,
    gridAutoRows: Math.floor(tw / best.ratio) + 'px'
  }
})

watch(gallery, el => {
  galleryObserver && galleryObserver.disconnect()
  galleryObserver = null
  if (el && typeof ResizeObserver !== 'undefined') {
    galleryObserver = new ResizeObserver(([entry]) => {
      galleryBox.value = { w: entry.contentRect.width, h: entry.contentRect.height }
    })
    galleryObserver.observe(el)
  }
})

const sideOpen = computed(() => cinemaActive.value ? !session.cinema.panelCollapsed : panel.value)
function setSide(open) {
  if (cinemaActive.value) {
    setCinemaPanelCollapsed(!open)
  }
  else {
    panel.value = open
  }
}
function openSide(which) {
  tab.value = which
  setSide(true)
}
function closeSide() {
  setSide(false)
}
function toggleSide(which) {
  if (sideOpen.value && tab.value === which) {
    closeSide()
  }
  else {
    openSide(which)
  }
}

const unread = ref(0)
watch(() => session.messages.length, (n, old) => {
  if (n > (old || 0) && !(sideOpen.value && tab.value === 'chat')) {
    unread.value += n - (old || 0)
  }
})
watch([tab, sideOpen], () => {
  if (sideOpen.value && tab.value === 'chat') {
    unread.value = 0
  }
})

const startedAt = Date.now()
const now = ref(Date.now())
let clock = null
const elapsed = computed(() => {
  const s = Math.max(0, Math.floor((now.value - startedAt) / 1000))
  const h = Math.floor(s / 3600)
  const mm = String(Math.floor(s / 60) % 60).padStart(2, '0')
  const ss = String(s % 60).padStart(2, '0')
  return h ? h + ':' + mm + ':' + ss : mm + ':' + ss
})

function hueOf(key) {
  let h = 0
  for (const ch of String(key || '')) {
    h = (h * 31 + ch.charCodeAt(0)) >>> 0
  }
  return Math.round((h * 137.508) % 360)
}

function roleLabel(p) {
  if (p.kind === 'SIP') return '电话'
  if (p.kind === 'INGEST') return '外部流'
  if (p.peerId === session.hostPeerId) return '房主'
  return p.peerId === session.peerId ? '本机' : (cinemaActive.value ? '观众' : '参会者')
}

function canTransferTo(p) {
  return isRoomHost()
    && p.peerId !== session.peerId
    && p.kind !== 'SIP'
    && p.kind !== 'INGEST'
}

async function giveHost(peerId) {
  await transferHost(peerId)
}

function peerHasVideo(p) {
  if (p.peerId === session.peerId) {
    return session.camOn || session.screenOn
  }
  return (p.tracks || []).some(t => t.kind === 'video')
}

function onResize() {
  narrow.value = window.innerWidth <= 760
}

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

async function togglePauseCinema() {
  await toggleCinemaPause()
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

onMounted(() => {
  window.addEventListener('keydown', onKey)
  window.addEventListener('resize', onResize)
  clock = setInterval(() => { now.value = Date.now() }, 1000)
  if (narrow.value) {
    panel.value = false
    if (cinemaActive.value) {
      setCinemaPanelCollapsed(true)
    }
  }
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKey)
  window.removeEventListener('resize', onResize)
  clearInterval(clock)
  galleryObserver && galleryObserver.disconnect()
})
</script>
