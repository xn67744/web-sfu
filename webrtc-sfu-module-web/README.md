# webrtc-sfu-module-web

图云 SFU 浏览器端。对接 `webrtc-sfu-server` 信令协议 **v2**，底座与产品一致。

| 入口 | 说明 |
|---|---|
| `/` | 会议产品：大厅 → 会议室（宫格 / 演讲者 / 影院） |
| `/demo/index.html` | 单页测试台（同一 SDK） |
| `legacy/` | 改造前 HTML，**不**对接协议 v2，仅存档 |

**目录**

- [1. 环境条件](#1-环境条件)
- [2. 依赖服务](#2-依赖服务)
- [3. 安装与启动](#3-安装与启动)
- [4. 构建与部署](#4-构建与部署)
- [5. 技术栈](#5-技术栈)
- [6. 目录](#6-目录)
- [7. 前端架构](#7-前端架构)
- [8. 功能说明（开发向）](#8-功能说明开发向)
- [9. 排障](#9-排障)
- [10. 相关文档](#10-相关文档)

---

## 1. 环境条件

| 项 | 要求 | 说明 |
|---|---|---|
| **Node.js** | **18+**，推荐 20 LTS / 22 | Vite 6 的下限；本仓库开发机为 `v22.14.0` |
| **npm** | 9+ | 仓库带 `package-lock.json`，用 `npm ci` 可复现依赖 |
| 浏览器 | Chrome / Edge 最新版 | 需要 WebRTC、WebGL（MediaPipe WASM） |
| 前端端口 | `5173` | `npm run dev` / `npm run preview` |
| SFU 端口 | `8092`（HTTP/WS）、UDP `40000–40999` | 见下一节 |
| HTTPS | **非 localhost 访问必须** | `getUserMedia` 在 `http://192.168.x.x` 下会被浏览器拒绝 |

本模块自身不需要 JDK、Python、CUDA。但**没有 SFU 就打不开会议**，前端只是一层客户端。

---

## 2. 依赖服务

| 服务 | 端口 | 必需 | 作用 | 安装与启动文档 |
|---|---|---|---|---|
| **webrtc-sfu-server** | `8092` + UDP `40000–40999` | ✅ 必需 | 房间、信令、媒体转发 | [Java 模块说明](../webrtc-sfu-module-java/README.md) → [服务端文档](../webrtc-sfu-module-java/webrtc-sfu-server/docs/README.md) |
| recon-sidecar | `9200` | ⬜ 可选 | 「3D 实时重建」卡片 | [recon-sidecar/README.md](../recon-sidecar/README.md) |
| speech-translate | `9108` | ⬜ 可选 | 中英实时翻译（GPU） | [tools/speech-translate/README.md](../tools/speech-translate/README.md) |
| Android 客户端 | — | ⬜ 可选 | 手机进房 / SFU 话机 | [webrtc-sfu-module-android/README.md](../webrtc-sfu-module-android/README.md) |

- 可选服务不启动不影响开会，只是对应功能入口不出现或提示「服务未启用」。
- 两个可选服务都靠 SFU 的配置指向，改 `application.yml` 后需要重启 SFU：
  - `sfu.reconstruction.sidecar-url`（默认 `http://127.0.0.1:9200`）
  - `sfu.translation.sidecar-url`（默认 `ws://127.0.0.1:9108/v1/stream`）

**最小可运行组合**：`webrtc-sfu-server` + 本模块。

---

## 3. 安装与启动

### 3.1 启动 SFU（必需，另开一个终端）

```bash
# 仓库根目录，需要 JDK 17+ / Maven
mvn -DskipTests -DskipSip package
java -jar webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar
```

跨机器访问（手机、其他电脑）必须加 `--sfu.ice.announced-ip=<对端可达的 IP>`。
完整参数见 [操作手册 §2](../docs/OPERATION.md) 与 [DESIGN.md §10](../webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md)。

### 3.2 启动前端

```bash
cd webrtc-sfu-module-web
npm ci                # 首次；没有 lock 变更时比 npm install 更稳
npm run dev           # → http://localhost:5173/?room=demo
```

`vite.config.js` 把 `/api`、`/ws` 代理到 `http://127.0.0.1:8092`（第 5 行的 `sfu` 常量）：

```js
const sfu = 'http://127.0.0.1:8092'   // SFU 不在本机时改这里
```

不改代码的替代方案：大厅「连接设置」填 `主机:8092` 或 `ws://主机:8092/ws` 直连。

### 3.3 局域网 / 手机访问

`server.host: true` 已监听 `0.0.0.0`，用 `http://<PC-IP>:5173` 可以从手机打开页面，但：

- 浏览器只在 **localhost 或 HTTPS** 下允许摄像头，局域网 HTTP 会拿不到媒体流；
- 需要自签证书、或用 Nginx/Caddy 反代加 TLS，才能真机联调。

---

## 4. 构建与部署

```bash
npm run build         # dist/，站点根路径 /
npm run build:sfu     # dist/，base=/sfu/（Nginx 子路径）
npm run preview       # 本地预览 dist/，同样带 /api /ws 代理
```

也可以不写死子路径，用环境变量：`SFU_BASE=/sfu/ npm run build`。

生产部署要点：

1. 静态资源放到站点目录；
2. 反向代理 `/ws`（WebSocket 升级）与 `/api` 到 SFU `8092`；
3. 使用 WHIP/WHEP 时再反代 `/whip`、`/whep`；
4. 非 localhost 采集必须 HTTPS；
5. 部署后确认浏览器加载的是新构建的 `main-*.js`（`base` 配错会表现为白屏）。

Nginx 配置示例见 [操作手册 §2](../docs/OPERATION.md)。

---

## 5. 技术栈

- Vue 3（Composition API）+ Vue Router
- Vite 6（`vite.config.js`：`/api`、`/ws` 开发代理，`host: true`）
- 自研 `src/sdk/sfu-client.js`（ES Module）
- 人物分割：MediaPipe（`public/mediapipe/`，本地资源）

---

## 6. 目录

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
├── vite.config.js
└── package.json
```

---

## 7. 前端架构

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

### 7.1 常用事件 / 方法

事件：`joined`、`track` / `trackRemoved`、`peerJoined` / `peerLeft`、`activeSpeaker`、`message`、`sipState`、…  
方法：`connect`、`publish`、`unpublish`、`replaceTrack`、`setQuality`、`startIngest`、`sipCall`、`request`。

---

## 8. 功能说明（开发向）

### 8.1 布局与影院

| 模式 | 实现要点 |
|---|---|
| 宫格 / 演讲者 | `Room.vue` + `VideoTile`；演讲者主画面 `stageTile()` |
| 影院 | 房主广播 `__cinema__` 信令；本地文件 `captureStream` + `source:cinema`；网络流走 ingest |
| 电影 streamId | 服务端 `peerId-cinema`，与麦轨分离，避免盖住麦克风 |
| 首播无画面 | `VideoTile` 在 `rev` 变化时强制重绑 `srcObject`；服务端订阅时强制关键帧 |

操作步骤见 [操作手册 §4](../docs/OPERATION.md)。

### 8.2 人物背景虚化

发布端前处理后再 `publish`，SFU 不推理。

```text
Camera → rawCamStream → BackgroundBlurPipeline → camStream → publish
```

- 模式：`off` → `blur` → `virtual`（`useSession` + 大厅/会议室按钮）。
- 模型：`public/mediapipe/`；失败自动回退并提示。
- 仅本端摄像头；屏幕共享与远端不受影响。

### 8.3 改协议时

1. 改 `src/sdk/sfu-client.js`。
2. 同步服务端与 DESIGN §8。
3. 对齐 jar 内 `static/sfu-client.js`（IIFE 版）。
4. 测试页：改服务端 `static/index.html` 后跑 `node scripts/extract-demo.mjs`。

### 8.4 联调注意

- 远端音频不要依赖 `<video>`；以 `RemoteAudioBus` 为准。
- 「发言中」= 当前最响一人；「开麦」= 是否发布音频。
- 屏幕共享 `ended` → `unpublish('screen')`。
- 设备切换用 `replaceTrack`。
- 部署后确认浏览器加载的是新构建的 `main-*.js`（强刷）。

---

## 9. 排障

| 现象 | 常见原因 | 处理 |
|---|---|---|
| 页面白屏 / 资源 404 | `base` 与实际部署路径不符 | 根路径用 `npm run build`；`/sfu/` 子路径用 `npm run build:sfu` |
| 摄像头打不开、没有画面 | 非 localhost + 非 HTTPS | 用 `localhost` 访问，或给站点配 TLS |
| 一直「连接中」/ 401 | SFU 没启动、代理目标错、鉴权失败 | 确认 `8092` 在监听；检查 `vite.config.js` 的 `sfu` 常量；看大厅「连接设置」 |
| 局域网能进房但无媒体 | `announced-ip` 不可达 / UDP 端口未放行 | 启动时加 `--sfu.ice.announced-ip=<可达IP>`，放行 `40000–40999/udp` |
| 只有一个人在说话 | 用了 `<video>` 播远端音频 | 确认走 `RemoteAudioBus` |
| 改完代码刷新没变化 | 加载了缓存的旧 `main-*.js` | 硬刷新 / 清缓存，核对构建产物哈希 |

---

## 10. 相关文档

| 文档 | 用途 |
|---|---|
| [仓库总览](../README.md) | 项目结构、模块清单、快速开始 |
| [操作手册](../docs/OPERATION.md) | 部署、Nginx、开会、影院、虚化、排障 |
| [使用手册（Markdown）](../docs/USER-GUIDE.md) | 面向使用者的功能说明 |
| [服务端设计](../webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md) | 协议 v2、房间模型 |
| [服务端开发指南](../webrtc-sfu-module-java/webrtc-sfu-server/docs/DEVELOPER.md) | 服务端二次开发 |
| [recon-sidecar](../recon-sidecar/README.md) | 3D 实时重建侧车 |
| [speech-translate](../tools/speech-translate/README.md) | 实时翻译 GPU 侧车 |
| [Android](../webrtc-sfu-module-android/README.md) | 手机端进房 |

> `legacy/` 为早期试验页，消息格式不是协议 v2，产品路径不要引用。
