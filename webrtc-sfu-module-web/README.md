# webrtc-sfu-module-web

MTI SFU 浏览器端。对接 `webrtc-sfu-server` 信令协议 **v2**，底座与产品一致。

| 入口 | 说明 |
|---|---|
| `/` | 会议产品：大厅 → 会议室（宫格 / 演讲者 / 影院） |
| `/demo/index.html` | 单页测试台（同一 SDK） |
| `legacy/` | 改造前 HTML，**不**对接协议 v2，仅存档 |

- 仓库总览：[../README.md](../README.md)
- **操作手册**：[../docs/OPERATION.md](../docs/OPERATION.md)
- 服务端协议：[DESIGN.md](../webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md)

---

## 1. 技术栈

- Vue 3（Composition API）+ Vue Router
- Vite 6
- 自研 `src/sdk/sfu-client.js`（ES Module）
- 人物分割：MediaPipe（`public/mediapipe/`，本地资源）

开发代理：`/ws`、`/api` → `http://127.0.0.1:8092`（`host: true`，可局域网访问）。

---

## 2. 目录

```text
webrtc-sfu-module-web/
├── index.html
├── demo/index.html
├── public/mediapipe/          # 虚化模型与 wasm
├── src/
│   ├── sdk/sfu-client.js      # 信令 + 双 PeerConnection
│   ├── composables/useSession.js
│   ├── media/backgroundBlur.js
│   ├── views/Lobby.vue / Room.vue
│   ├── components/
│   │   ├── VideoTile.vue      # 画面（始终 muted，音频不走 video）
│   │   └── RemoteAudioBus.vue # 每路远端音频独立 <audio>
│   ├── styles/app.css
│   └── demo/page.js
├── scripts/extract-demo.mjs
└── package.json
```

---

## 3. 运行与构建

先启动 SFU（8092），再：

```bash
npm install
npm run dev           # http://localhost:5173/?room=demo
npm run build         # dist/，站点根路径 /
npm run build:sfu     # dist/，base=/sfu/（Nginx 子路径）
npm run preview
```

大厅「连接设置」：服务器留空走当前站点代理；直连填 `主机:8092` 或 `ws://…/ws`。

生产：静态资源 + 反代 `/ws`、`/api`（及可选 `/whip`、`/whep`）。非 localhost 采集需 HTTPS。步骤见 [操作手册 §2](../docs/OPERATION.md)。

---

## 4. 前端架构

```text
Lobby / Room
    │
    ▼
useSession  ←→  SfuClient
    │               │
getUserMedia    WebSocket /ws
blur pipeline   Publisher PC + Subscriber PC
RemoteAudioBus  ← 所有远端音频轨
```

- **SfuClient**：join/publish/subscribe、重连恢复、mid→track 同步、质量/录制/SIP 等。
- **useSession**：设备、影院状态、tile、聊天、权限 `can(...)`。
- **RemoteAudioBus**：每路远端麦克风/电影声一个 `<audio>`；`VideoTile` 画面始终静音，避免多路 `<video>` 只放出一人。
- 订阅 UI 以服务端 offer 的 `tracks` 映射为准（适配 m-line 复用）。

### 4.1 常用事件 / 方法

事件：`joined`、`track` / `trackRemoved`、`peerJoined` / `peerLeft`、`activeSpeaker`、`message`、`sipState`、…  
方法：`connect`、`publish`、`unpublish`、`replaceTrack`、`setQuality`、`startIngest`、`sipCall`、`request`。

---

## 5. 功能说明（开发向）

### 5.1 布局与影院

| 模式 | 实现要点 |
|---|---|
| 宫格 / 演讲者 | `Room.vue` + `VideoTile`；演讲者主画面 `stageTile()` |
| 影院 | 房主广播 `__cinema__` 信令；本地文件 `captureStream` + `source:cinema`；网络流走 ingest |
| 电影 streamId | 服务端 `peerId-cinema`，与麦轨分离，避免盖住麦克风 |
| 首播无画面 | `VideoTile` 在 `rev` 变化时强制重绑 `srcObject`；服务端订阅时强制关键帧 |

操作步骤见 [操作手册 §4](../docs/OPERATION.md)。

### 5.2 人物背景虚化

发布端前处理后再 `publish`，SFU 不推理。

```text
Camera → rawCamStream → BackgroundBlurPipeline → camStream → publish
```

- 模式：`off` → `blur` → `virtual`（`useSession` + 大厅/会议室按钮）。
- 模型：`public/mediapipe/`；失败自动回退并提示。
- 仅本端摄像头；屏幕共享与远端不受影响。

### 5.3 改协议时

1. 改 `src/sdk/sfu-client.js`。
2. 同步服务端与 DESIGN §8。
3. 对齐 jar 内 `static/sfu-client.js`（IIFE 版）。
4. 测试页：改服务端 `static/index.html` 后跑 `node scripts/extract-demo.mjs`。

### 5.4 联调注意

- 远端音频不要依赖 `<video>`；以 `RemoteAudioBus` 为准。
- 「发言中」= 当前最响一人；「开麦」= 是否发布音频。
- 屏幕共享 `ended` → `unpublish('screen')`。
- 设备切换用 `replaceTrack`。
- 部署后确认浏览器加载的是新构建的 `main-*.js`（强刷）。

---

## 6. 与旧版关系

`legacy/` 为早期试验页，消息格式不是协议 v2，产品路径不要引用。
