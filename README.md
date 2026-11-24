# 图云 WebRTC SFU

单机版 WebRTC SFU（Selective Forwarding Unit）。浏览器、OBS/ffmpeg（WHIP）把媒体推到服务端，服务端按订阅关系转发给其他参与者；编码一致时直接转发编码帧，不一致、订阅者要求降档或网络拥塞时，只对这一路做转码。

| 项 | 说明 |
|---|---|
| 版本 | 产品 **2.0.0-SNAPSHOT** |
| 服务端 | `webrtc-sfu-module-java/webrtc-sfu-server`，Spring Boot 3.4，Java 17+ |
| WebRTC 底座 | Maven Central **webrtc-java / webrtc-java-media 0.20.0** |
| 前端 | `webrtc-sfu-module-web`，Vue 3 + Vite，信令协议 **v2** |
| 默认端口 | HTTP/WS `8092`；媒体 UDP `40000`–`40999` |

**文档入口**

| 文档 | 用途 |
|---|---|
| **[docs/MTI-SFU使用手册.docx](docs/MTI-SFU使用手册.docx)** | **使用手册（图文版，43 页 / 25 张界面截图）**：每个功能一节，功能 → 入口 → 截图 → 字段表 → 操作步骤 → 验证，覆盖大厅、会中操作、布局、虚化、共享、录制、影院、手机端、翻译、SIP、排障 |
| [docs/USER-GUIDE.md](docs/USER-GUIDE.md) | 使用手册的 Markdown 版（同内容，便于网页查看与全文检索） |
| **[docs/OPERATION.md](docs/OPERATION.md)** | **操作手册**（部署、开会、影院、虚化、排障） |
| [docs/README.md](docs/README.md) | 文档索引 |
| [docs/screenshots/](docs/screenshots) | 手册引用的 25 张界面截图（1440×900 桌面 + 390×844 手机） |
| [DESIGN.md](webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md) | 服务端架构与协议 |
| [DEVELOPER.md](webrtc-sfu-module-java/webrtc-sfu-server/docs/DEVELOPER.md) | 服务端开发指南 |
| [web README](webrtc-sfu-module-web/README.md) | 前端与 SDK |
| [RECON-3D.md](docs/RECON-3D.md) | 3D 实时重建：架构、接口、验收、排障 |
| [TRANSLATION.md](docs/TRANSLATION.md) | 实时翻译：架构、信令对接、部署 |

---

## 1. 架构概览

```text
浏览器 / OBS(WHIP) / 播放器(WHEP) / SIP / 文件·RTSP·HLS
        │              │              │            │
        ▼              ▼              ▼            ▼
   WebSocket /ws    REST /whip     SipBridge   IngestService
   REST /api        REST /whep
        └──────────────┬──────────────┴────────────┘
                       ▼
                  RoomManager ── Room ── Peer（串行执行器）
                       │                   ├─ PublisherSession（收）
                       │                   └─ SubscriberSession（发）
                       ▼
              TrackForwarder（编码帧分发）
                 ├─ FORWARD → SendSlot 注入编码帧（零转码）
                 └─ 需要时 → TRANSCODE / 录制 / 快照 / 分析
                       ▲
              WebRtcEngine（唯一 PeerConnectionFactory）
```

要点：单工厂、每 Peer 串行队列、发布/订阅双连接、默认零转码转发。SIP / WHIP / WHEP / 接入流均建模为房间内 `Peer`。

---

## 2. 仓库结构

```text
webrtc-sfu/
├── pom.xml                         ← 产品聚合：gateway + sfu-server + sip-gateway-demo
├── docs/                           ← 操作手册与文档索引
├── webrtc-sfu-module-java/         ← Java（0.20.0）
│   ├── webrtc-sfu-server/          ← 现行 SFU 2.0
│   ├── webrtc-sip-gateway/         ← SIP 信令库
│   ├── webrtc-sip-gateway-demo/    ← 网关独立演示
│   └── webrtc-demo/                ← 历史 demo（已用 0.20.0，非产品路径）
├── webrtc-sfu-module-web/          ← 会议前端
├── webrtc-sfu-module-android/      ← Android 开会 + 话机（Gradle，协议 v2）
├── recon-sidecar/                  ← 实时 3D 重建 GPU 侧车（Python，可选）
└── tools/speech-translate/         ← 实时翻译 GPU 侧车（Python，可选）
```

产品构建入口：仓库根 `pom.xml`。不再包含本地 webrtc-java 0.7 / jni / `webrtc-sfu-lib`。

---

## 3. 功能一览

| 能力 | 说明 |
|---|---|
| 多人会议 | 房间、成员、订阅、聊天、踢人；宫格 / 演讲者 / 影院 |
| 媒体转发 | VP8/H264/AV1 + Opus；默认编码帧转发 |
| 按订阅者转码 | 码率 / 分辨率 / 帧率；编解码不兼容时自动转码 |
| 自适应 | 时间层降档 → 转码降码率；带宽恢复后回升 |
| 多人语音 | 前端每路远端音频独立播放（不依赖「发言中」标签） |
| 发言人指示 | audio level 选当前最响一人（UI 标签，非互斥开麦） |
| 影院模式 | 房主播本地文件或网络流；成员默认关摄像头、共享语音 |
| 背景虚化 | **客户端**分割后再发布；SFU 只转发 |
| 录制 / 快照 | 单人或整房间；服务端 JPEG 快照 |
| 外部流 | 文件 / RTSP / HTTP-FLV / HLS 等接入；RTMP 可走 ffmpeg 中继 |
| WHIP / WHEP | OBS、ffmpeg 推拉流 |
| SIP | 外呼、来电进房（可选 profile） |
| 实时翻译 | 收听者指定对方说中文或英文；GPU sidecar 合成译文，只送给这个人。安装见 [tools/speech-translate](tools/speech-translate/README.md)，架构见 [docs/TRANSLATION.md](docs/TRANSLATION.md) |
| 实时 3D 重建 | 侧车以 WHEP 订阅房间视频、重建点云后作为普通视频轨回推（`recon-<session>`）。安装见 [recon-sidecar](recon-sidecar/README.md)，设计见 [docs/RECON-3D.md](docs/RECON-3D.md) |
| 鉴权 | 入会 HMAC；REST `X-Api-Key` |

---

## 4. 快速开始

```bash
# 1) 编译并启动 SFU（仓库根）
mvn -DskipTests -DskipSip package
java -jar webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar

# 2) 前端（另开终端）
cd webrtc-sfu-module-web && npm install && npm run dev
# → http://localhost:5173/?room=demo
```

跨机器访问时增加 `--sfu.ice.announced-ip=<可达IP>`。  
Ubuntu 22.04 首次上机（非 Docker、含翻译/3D sidecar）见 **[首次部署指南](docs/部署文档/首次部署-Ubuntu22.04.md)**。  
日常操作、影院、虚化、Nginx、排障见 **[操作手册](docs/OPERATION.md)**。

**功能怎么用**（带界面截图与逐步操作）见 **[使用手册](docs/MTI-SFU使用手册.docx)**：大厅进门 → 会中基本操作 → 画面布局与观看控制 → 背景虚化 → 屏幕共享 → 录制与快照 → 影院放映（含文档朗读）→ 手机端参会 → 成员管理 → 实时翻译 → SIP 外呼与外部流 → 连接统计 → 故障速查。

---

## 5. 配置摘要

| 配置 | 含义 |
|---|---|
| `server.port` | HTTP/WS，默认 `8092` |
| `sfu.ice.announced-ip` | 对端可达的 ICE 地址（云上必填） |
| `sfu.ice.min-port` / `max-port` | 媒体 UDP 范围，默认 40000–40999 |
| `sfu.auth.secret` / `api-key` | 入会令牌与管理 API 密钥 |
| `sfu.translation.*` | 实时翻译 sidecar 地址，默认 `ws://127.0.0.1:9108/v1/stream` |
| `sfu.reconstruction.*` | 3D 重建 sidecar（`enabled`、`sidecar-url`，默认 `http://127.0.0.1:9200`） |
| `sfu.sip.*` | SIP 桥接（`enabled`、`local-ip`、`domain`…） |
| `sfu.ingest.ffmpeg-path` | 可选；纯 RTMP 时做中继 |

完整项见 [DESIGN.md §10](webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md) 与 `application.yml`。

---

## 6. 模块文档

| 模块 | 说明 |
|---|---|
| [webrtc-sfu-server](webrtc-sfu-module-java/webrtc-sfu-server/docs/README.md) | 设计 + 开发指南 |
| [webrtc-sfu-module-web](webrtc-sfu-module-web/README.md) | 前端、SDK、虚化/影院 |
| [webrtc-sip-gateway](webrtc-sfu-module-java/webrtc-sip-gateway/README.md) | SIP 信令库 |
| [webrtc-sip-gateway-demo](webrtc-sfu-module-java/webrtc-sip-gateway-demo/README.md) | 网关单独联调 |
| [webrtc-demo](webrtc-sfu-module-java/webrtc-demo/README.md) | 历史 demo（对照用） |
| [webrtc-sfu-module-android](webrtc-sfu-module-android/README.md) | Android 进房开会 + SFU 话机 |
| [recon-sidecar](recon-sidecar/README.md) | 实时 3D 重建侧车：环境、安装、REST、重建器 |
| [tools/speech-translate](tools/speech-translate/README.md) | 实时翻译侧车：环境、权重、变量、就绪日志 |

---

## 7. 已知限制

- SIP 未与真实 FreeSWITCH 完整联调。
- 未做大规模并发压测。
- 尚无空间层 Simulcast、多节点级联、多方混音（MCU）。
- 帧处理 SPI 可接 AI；处理后画面回推房间尚未产品化。

路线图见设计文档 §13。
