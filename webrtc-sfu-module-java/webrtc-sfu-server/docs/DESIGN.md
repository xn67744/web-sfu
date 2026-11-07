# MTI WebRTC SFU 2.0 设计文档

> 模块：`webrtc-sfu-server`；底座：webrtc-java **0.20.0**（原系统基于 0.6.0）；运行时：Java 17+，Spring Boot 3.4  
> 文档索引：[README.md](README.md) · 开发指南：[DEVELOPER.md](DEVELOPER.md) · 仓库总览：[../../../../README.md](../../../../README.md)

## 1. 背景与目标

原系统（`webrtc-demo/webrtc-sfu`）已经跑通了推流、拉流、录制、播放文件和 SIP 呼叫，但实际使用中有三个问题：

1. **不稳定**：多人场景容易卡死、断流，资源越用越多。
2. **媒体处理能力弱**：每个订阅者都要重新编码一次，CPU 很快打满；录制、接入外部流都是在 JNI 层硬写的。
3. **难以扩展**：业务逻辑和 WebRTC 细节耦合在一起，静态全局变量多，新功能很难加。

2.0 的目标：

- 在 0.20.0 新能力的基础上，做一个**真正的 SFU**：默认零转码转发编码帧，只在需要时才转码。
- **稳定性优先**：明确的线程模型、全异步、完整的资源回收、断线自愈。
- **媒体处理能力**：录制、外部流接入（文件/RTSP/RTMP/HLS）、快照、服务端帧分析 SPI、按订阅者转码和自适应码率。
- **互通**：WHIP/WHEP（OBS、ffmpeg、GStreamer 等可直接推拉流）、SIP（FreeSWITCH）。
- 保留旧系统的全部业务能力（见 §9 的新旧协议映射）。

## 2. 原系统问题诊断

| 问题 | 根因 | 2.0 的做法 |
|---|---|---|
| 多人时卡死 | 每条连接各建一个 `PeerConnectionFactory`，再把 A 工厂的轨道交给 B 工厂的连接，跨工厂共享线程和对象；回调里调用 `Thread.sleep` 和同步等待，阻塞了 WebRTC 的信令线程 | 全进程**只用一个工厂**；原生回调只投递任务、从不阻塞（§4.1） |
| CPU 打满 | 每个订阅者都“解码→再编码”一份 | 编码帧直接注入发送端（`RTCEncodedVideoFrameInjector`），默认**零转码** |
| 资源泄漏、越跑越慢 | 连接、轨道、录制器没有统一的生命周期；静态 Map 只增不减 | 资源挂在 `Peer` 上，离开房间时统一按顺序释放 |
| 状态错乱 | 静态全局状态（`WebrtcSfuApplication.configuration` 等）被多个呼叫共用 | 状态限定在房间/参与者对象内，每个参与者一个串行执行器 |
| 断线后无法恢复 | 没有 ICE 重启，也没有重连 | 服务端检测断开后发起 ICE restart；SDK 自动重连、重新入会并恢复发布 |

## 3. 总体架构

```mermaid
flowchart LR
  subgraph Clients
    B[浏览器 SDK<br/>sfu-client.js]
    O[OBS / ffmpeg<br/>WHIP]
    V[播放器<br/>WHEP]
    S[SIP / FreeSWITCH]
    F[文件 / RTSP / RTMP]
  end
  subgraph SFU["webrtc-sfu-server"]
    WS[信令 /ws<br/>协议 v2] --> RM[RoomManager]
    REST[REST /api<br/>WHIP/WHEP] --> RM
    RM --> R[Room]
    R --> P[Peer<br/>串行执行器]
    P --> PUB[PublisherSession<br/>接收 PC]
    P --> SUB[SubscriberSession<br/>发送 PC]
    PUB --> TF[TrackForwarder<br/>编码帧分发]
    TF -->|编码帧 零转码| SS[SendSlot]
    TF -->|解码帧| MP[录制 / 快照 / 分析<br/>转码中继]
    SS --> SUB
    ENG[WebRtcEngine<br/>唯一的工厂 + 线程池]
  end
  B <--> WS
  O --> REST
  V <--> REST
  S <--> SIP[SipBridgeService]
  F --> ING[IngestService]
  SIP --> R
  ING --> R
```

### 3.1 包结构

| 包 | 职责 |
|---|---|
| `rtc` | `WebRtcEngine`（唯一的工厂、ICE 端口范围、编解码偏好、线程池）、`Rtc`（回调转 `CompletableFuture`）、`SerialExecutor`、`SdpUtils`、`Frames` |
| `room` | `RoomManager`、`Room`、`Peer`、`PublisherSession`、`SubscriberSession`、异常与事件 |
| `forward` | `TrackForwarder`（一条发布轨道）、`SendSlot`（一条订阅轨道）、`QualityRequest` |
| `media` | 录制、外部流接入、快照、帧处理 SPI、运动检测 |
| `interop` | WHIP、WHEP、`PublisherFollower`（跟随发言人或指定发布者） |
| `signaling` | WebSocket 协议 v2、扩展点 `SignalingExtension` |
| `api` | REST 管理接口、WHIP/WHEP 端点、API Key 过滤器 |
| `auth` / `stats` | HMAC 入会令牌；统计与 Prometheus 指标 |
| `sip`（`src/sip/java`） | SIP 桥接，Maven profile `sip` 中编译 |

## 4. 核心设计

### 4.1 线程模型（稳定性的基础）

- **一个工厂**：`WebRtcEngine` 只创建一个 `PeerConnectionFactory`，配合 `HeadlessAudioDeviceModule`（服务端没有声卡）。所有连接共享工厂的信令、工作和网络三个线程。
- **每个参与者一个 `SerialExecutor`**：信令请求、原生回调、房间事件全部投递到这个执行器上串行执行。参与者内部不需要加锁，也不会重入。
- **原生回调只投递、从不阻塞**：`onIceCandidate`、`onTrack`、`onConnectionChange` 这些回调只调用 `executor.execute(...)`。在原生回调里阻塞或同步等待，是旧系统卡死的直接原因（实测见 §11）。
- **全异步 SDP**：`Rtc` 把回调式 API 包装成 `CompletableFuture`，后续步骤用 `*Async(executor)` 回到参与者的执行器上执行。
- **帧路径无锁**：`TrackForwarder.transform` 运行在接收端的变换线程上，只读 volatile 字段和并发集合。
- **视频 sink 不加锁**：libwebrtc 的 `VideoBroadcaster` 在分发帧和 `removeSink` 时持有同一把锁，所以 sink 回调里再去拿 Java 锁就可能死锁。转码中继的 sink 完全不拿锁，靠“`removeSink` 返回后不会再被回调”这一保证来安全释放。

### 4.2 连接模型

每个参与者有两条连接：

- **发布连接**：客户端发 offer，服务端回 answer。客户端增减轨道时重新发 `publish` 即可（重协商串行执行）。
- **订阅连接**：服务端发 offer，客户端回 answer。服务端维护一个重协商队列：协商进行中又有变化时合并成一次；超时自动回滚并重试，连续 3 次超时视为客户端失联。

订阅侧的 m-line（transceiver）**会复用**：退订后 transceiver 置为 inactive，下一个同类轨道直接复用，SDP 不会无限变长。每次 offer 都附带 `tracks`（mid → 轨道信息）映射，客户端据此识别每一路流。

### 4.3 转发路径：默认零转码

```mermaid
flowchart LR
  RX[发布者 RTP] --> T["TrackForwarder.transform<br/>（接收端编码帧变换）"]
  T -->|"编码帧 + 关键帧门控 + 时间层过滤"| I1[SendSlot A<br/>Injector]
  T --> I2[SendSlot B<br/>Injector]
  T -->|帧继续交给| D[服务端解码器]
  D --> REC[录制 / 快照 / 分析]
  D --> RL["转码中继轨道<br/>（重打时间戳）"] --> E[SendSlot C<br/>编码器 TRANSCODE]
```

- **FORWARD 模式**：`TrackForwarder` 是发布者接收端的编码帧变换器，把每一帧编码数据分发给所有订阅者的 `SendSlot`，后者通过 `RTCEncodedVideoFrameInjector` / `RTCEncodedAudioFrameInjector` 直接注入发送端。**没有解码，也没有编码**，CPU 开销接近 0。
- **关键帧门控**：新订阅、恢复、取消静音和切回转发时，slot 先丢弃非关键帧，直到第一个关键帧到达，同时节流地向发布者请求关键帧（`keyFrameMinInterval`，默认 500ms），避免关键帧风暴。
- **时间层过滤**：发布端开启 VP8/AV1 的 L1T3 时，slot 可以只转发低时间层（帧率减半或降到 1/4），**不转码就能降码率**。
- **TRANSCODE 模式**：编解码不兼容（例如发布者是 H264、订阅者只支持 VP8，或发布者是 Opus、订阅者只接受 PCMU）、订阅者主动要求（`setQuality`）、或网络拥塞时，slot 改为发送服务端解码后再编码的流。视频可以按订阅者设置码率、帧率和分辨率。订阅 offer 把发布者的编码放在最前，后面跟上 `codecs.audio` / `codecs.video` 里的其余编码作为回退，对端选了回退编码就自动转码。
- **服务端解码始终开启**：帧变换器不调用 `drop()`。实测丢弃帧会让 libwebrtc 认为解码器异常，持续请求关键帧（6 秒内约 15 个）。解码出的帧同时供录制、快照、分析和转码使用。

#### 转码中继（2.0 新增，解决 H264 转码掉帧）

把远端轨道直接 `replaceTrack` 给编码器时，帧携带的是发送端估算的 NTP 采集时间。OpenH264 的码控据此计算输入帧率（日志里的 `Actual input framerate 0`），结果会跳掉大部分帧。实测 H264 转码只有约 2–7 fps。

2.0 为每条被转码的轨道按需创建**一条中继轨道**：解码帧经 sink 推入本地 `CustomVideoSource`，打上单调递增的新时间戳；所有转码 slot 共享这条轨道，引用计数归零时释放。实测 H264 转码恢复到约 28 fps。VP8 直接转码时帧率在 5–28 fps 之间大幅波动，经中继后稳定在约 29 fps。中继轨道也是将来做服务端画面处理（水印、叠字、打码）的接入点。

### 4.4 自适应码率（拥塞控制）

`SubscriberSession.tick()` 每秒读取订阅连接所选候选对的 `availableOutgoingBitrate`，与各 slot 的源码率比较：

1. **降级第一步**：只转发较低的时间层（不转码，开销为零）。
2. **降级第二步**：带宽持续低于需求（`downgradeAfterSeconds`，默认 4s）时切到 TRANSCODE，目标码率按可用带宽分配，下限为 `transcodeMinBitrateKbps`。
3. **恢复**：带宽持续充足（`upgradeAfterSeconds`，默认 12s，用迟滞避免来回抖动）后逐级恢复到原画转发。

每次变化都会向客户端推送 `qualityChanged` 通知。

### 4.5 发言人检测

服务端从音频帧的 audio level 扩展头读取各发布者的音量，按 `speaker.interval`（300ms）评估最响的人，设有门限 `threshold` 和保持时间 `hold`（1.5s，防止频繁切换），切换时广播 `activeSpeaker`。WHEP 和 SIP 的“跟随发言人”模式也基于这一结果。

### 4.7 实时语音翻译

翻译不走编码帧转发。收听者调用 `setTranslation` 后，`TranslationService` 在该发布者已解码的麦克风上挂 sink，把 16 kHz PCM 送到本机 sidecar；合成语音经该收听者订阅连接上的 `source=translation` 音轨发回。其他人的原声转发不变。模型、部署和客户端播放规则见 [docs/TRANSLATION.md](../../../docs/TRANSLATION.md)。

### 4.6 可靠性

| 场景 | 处理 |
|---|---|
| ICE 断开 | 等待 `disconnectTimeout`（10s），仍未恢复按失败处理 |
| ICE 失败 | 订阅连接由服务端发起 ICE restart；发布连接通知客户端 `iceRestart`；最多 3 次，之后移出房间 |
| 信令断开 | SDK 自动重连（指数退避，最长 15s），用同一个 `peerId` 重新入会（新会话替换旧会话）并恢复发布 |
| 客户端无响应 | `idleTimeout`（45s）内没有任何消息则清理；SDK 每 15s 发一次 `ping` |
| 订阅协商超时 | 回滚后重试，连续 3 次超时则移出 |
| 资源释放 | `Peer.dispose()` 依次关闭附属资源（录制、接入、桥接）、订阅连接、发布连接；发送端先解除轨道再释放 |
| 容量保护 | `maxRooms`、`maxPeersPerRoom`、`maxTracksPerPeer` |

## 5. 媒体处理

| 能力 | 实现 | 说明 |
|---|---|---|
| 录制 | `RecordingService` + webrtc-java `MediaRecorder` | 可录单个参与者或整个房间（之后加入的人自动开始录）；按 mkv → webm → mp4 依次回退；轨道变化时去抖后分段；REST 可列出和下载文件 |
| 外部流接入 | `IngestService` + `MediaFileSource` | 文件、RTSP、RTMP、HTTP、HLS；只解码、编码各一次，通过进程内回环连接作为普通发布者进入房间，因此录制、转码、WHEP 都对它生效；可循环播放 |
| 快照 | `SnapshotService` | 从服务端解码帧取一帧，转换成 JPEG（支持限制宽度和设定质量） |
| 帧处理 SPI | `VideoFrameProcessor` | 实现接口并注册为 Spring Bean 即可，按 `maxFps` 采样，在工作线程池上异步执行，拿到的是拷贝出来的 I420 帧 |
| 运动检测 | `MotionDetectionProcessor` | 内置示例：对 Y 平面做降采样差分，超过阈值时广播 `motion`，有冷却时间 |

> I420 帧的所有权：`NativeI420Buffer.toI420()` 直接返回自身且**不增加引用计数**，对它调用 `release()` 会释放解码器自己的帧，导致转码几乎断流（实测见 §11）。统一使用 `Frames.ownedI420()` 拷贝出一份由调用方持有的帧。

## 6. 互通

### 6.1 WHIP / WHEP

- `POST /whip/{room}?name=`，body 为 SDP offer → `201`，body 为 answer，`Location` 指向会话；`DELETE` 该 URL 结束推流。
- `POST /whep/{room}?peerId=`：指定 `peerId` 则观看该发布者，不指定则**跟随当前发言人**（相当于一路现成的“导播流”）。
- WHIP/WHEP 不支持 trickle，服务端在 ICE 收集完成后再返回 answer。

### 6.2 SIP 桥接（替代旧的 `sipCall`）

一通 SIP 呼叫是房间里一个类型为 `SIP` 的参与者，只有一条 sendrecv 连接：

- **SIP → 房间**：对端发来的音视频作为普通发布轨道进入房间，所有人都能听到，也可以录制。
- **房间 → SIP**：跟随一个发布者，默认是发起呼叫的人（`follow: "me"`），也可以是当前发言人或指定的人；同样默认零转码，编解码不兼容时自动转码。
- 外呼：`sipCall {number}`（WebSocket）或 `POST /api/rooms/{room}/sip`；挂断：`sipHangup` 或 `DELETE /api/sip/{peerId}`；呼叫状态通过房间广播 `sipState`（dialing / calling / ringing / connected）。
- 来电：配置 `sfu.sip.incoming-room` 后，来电自动进入该房间，未配置时拒接。
- SIP 没有 trickle：offer 中带上全部候选，并把 `c=` 地址改写为 `announced-ip` 或 `local-ip`。
- **前提**：对端必须使用 WebRTC 媒体（ICE + DTLS-SRTP），例如 FreeSWITCH 开启 WebRTC 的 profile。纯 RTP/AVP 的话机需要经 FreeSWITCH 做媒体桥接。

## 7. 安全

- **入会令牌**：配置 `sfu.auth.secret` 后，`join` 必须携带 HMAC-SHA256 令牌，令牌绑定房间、peerId（可选）、权限和过期时间。权限包括 `publish`、`subscribe`、`record`、`ingest`、`admin`。用 `POST /api/tokens` 签发。
- **管理接口**：配置 `sfu.auth.api-key` 后，`/api/**` 需要请求头 `X-Api-Key`。
- 未配置 secret 时为开放模式，**仅用于开发**。

## 8. 信令协议 v2

WebSocket 地址为 `/ws`，消息格式是 JSON：

```text
请求   {"id": 1, "method": "publish", "data": {...}}
响应   {"id": 1, "ok": true, "data": {...}}  或  {"id": 1, "ok": false, "error": {"code": "FORBIDDEN", "message": "..."}}
通知   {"method": "trackPublished", "data": {...}}      // 不带 id
```

### 8.1 客户端请求

| 方法 | 参数 | 说明 |
|---|---|---|
| `join` | `room, name?, peerId?, token?, metadata?, autoSubscribe?` | 返回 `peerId`、`room`（含成员和轨道）、`iceServers`、`videoCodecs`、`permissions`、`features` |
| `publish` | `sdp, tracks: {mid: source}` | 发布连接的 offer，返回 answer；增减轨道或 ICE restart 时再次调用 |
| `trickle` | `target: publisher\|subscriber, candidate` | ICE 候选 |
| `answer` | `sdp` | 回复服务端的订阅 offer |
| `subscribe` | `trackIds[]` 或 `peerId`，`quality?` | 手动订阅（`autoSubscribe=false` 时使用） |
| `unsubscribe` / `pause` / `resume` | `trackIds[]` 或 `peerId` | 暂停后服务端不再发送该轨道，恢复时从关键帧开始 |
| `setQuality` | `trackId, mode: auto\|forward\|transcode, maxBitrateKbps?, maxFramerate?, scaleResolutionDownBy?, maxTemporalLayer?` | 按订阅者设置画质 |
| `mute` | `trackId, muted` | 服务端静音（他人的轨道需要 `admin` 权限） |
| `startRecording` / `stopRecording` | `scope: peer\|room, peerId?` | 需要 `record` 权限 |
| `startIngest` / `stopIngest` | `url, name?, loop?` / `peerId` | 需要 `ingest` 权限 |
| `snapshot` | `trackId, maxWidth?, quality?` | 返回 base64 JPEG |
| `getStats` / `getRoom` | – | 本人连接统计 / 房间状态 |
| `message` | `data, to?` | 业务消息，发给单人或全房间 |
| `kick` | `peerId` | 需要 `admin` 权限 |
| `sipCall` / `sipHangup` / `sipStatus` | `number, follow?, video?` / `peerId` | SIP 扩展（启用时可用） |
| `setTranslation` | `peerId, sourceLang: zh\|en\|off, targetLang?` | 只给当前连接翻译该成员；`off` 去掉译文轨。见 [翻译文档](../../../docs/TRANSLATION.md) |
| `ping` / `leave` | – | 心跳 / 离开 |

### 8.2 服务端通知

`offer`（订阅 offer，附 mid→轨道映射）、`trickle`、`iceRestart`、`peerJoined`、`peerLeft`、`trackPublished`、`trackUnpublished`、`trackMuted`、`activeSpeaker`、`qualityChanged`、`message`、`recordingStarted`、`recordingStopped`、`motion`、`translation`（字幕：`peerId`、`sourceText`、`text`）、`sipState`、`kicked`。

### 8.3 旧协议到新协议的映射

| 旧消息（`MsgType`） | 新协议 |
|---|---|
| `create` + `sdp` + `candidate(s)` | `join` → `publish`（offer/answer）+ `trickle`；订阅侧由服务端自动 `offer` |
| `push {to}` | `publish`（房间内其他人自动订阅；需要定向推送时，订阅方用 `autoSubscribe=false` + `subscribe`） |
| `pull {src}` | `subscribe {peerId}` 或 `subscribe {trackIds}` |
| `openVideo` / `closeVideo` / `openAudio` / `closeAudio` | 接收侧：`resume` / `pause`；发送侧：`mute`（服务端静音）或客户端 `unpublish` |
| `close` | `leave` |
| `getClientIds` / `getPushRemoteClientIds` / `getReciveLocalClientIds` | `getRoom`（成员、各自发布的轨道），`getStats`（自己正在接收的轨道） |
| `definition`（分辨率档位） | `setQuality`（码率、帧率、缩放、时间层，按订阅者生效） |
| `recordStream` / `stopRecordStream` | `startRecording` / `stopRecording`（单人或整个房间） |
| `playVideo` | `startIngest`（文件、RTSP、RTMP、HLS，可循环） |
| `sipCall` | `sipCall {number, follow}`，以及 `sipHangup` 和来电接入 |
| `dispatch` | 旧实现为空；业务调度消息用 `message`，跨节点调度见 §13 |

## 9. REST 管理接口

| 方法与路径 | 说明 |
|---|---|
| `GET /api/server` | 服务器概况（房间、参与者、轨道、订阅数，入流码率，内存，负载，可用编解码器） |
| `GET /api/rooms`，`GET/DELETE /api/rooms/{id}` | 房间列表、详情、关闭房间 |
| `POST /api/rooms/{id}/messages` | 向房间或个人推送业务消息 `{data, to?}` |
| `GET /api/rooms/{id}/peers/{peerId}/stats`，`DELETE .../peers/{peerId}` | 参与者统计、踢出 |
| `POST/DELETE /api/rooms/{id}/recording`，`POST/DELETE .../peers/{peerId}/recording` | 房间录制、单人录制 |
| `GET /api/recordings`，`GET /api/recordings/download?file=` | 录制文件列表、下载 |
| `POST /api/rooms/{id}/ingest`，`GET /api/ingest`，`DELETE /api/ingest/{peerId}` | 外部流接入 |
| `GET /api/tracks/{trackId}/snapshot?maxWidth=&quality=` | JPEG 快照 |
| `POST /api/tracks/{trackId}/mute` | 服务端静音 |
| `POST /api/tokens` | 签发入会令牌 `{room, peerId?, permissions[], ttlSeconds?}` |
| `POST /api/rooms/{id}/sip`，`GET /api/sip`，`DELETE /api/sip/{peerId}` | SIP 呼叫（启用时可用） |
| `/actuator/health`，`/actuator/prometheus` | 健康检查与指标（`sfu.rooms`、`sfu.peers`、`sfu.tracks`、`sfu.subscriptions`） |

## 10. 配置（`application.yml`，前缀 `sfu`）

| 分组 | 主要配置项（默认值） |
|---|---|
| `ice` | `servers`（STUN/TURN）、`client-servers`（下发给客户端，默认同 `servers`）、`min-port`/`max-port`（40000–40999）、**`announced-ip`（公网 IP，云主机和 NAT 后部署必须配置）**、`disable-tcp`、`enable-ipv6` |
| `codecs` | `video`（接收偏好 `[VP8, H264, AV1]`）、`audio`（订阅回退 `[opus, PCMU, PCMA, G722]`）、`hardware-acceleration`、`field-trials` |
| `publisher` | `max-video-bitrate-kbps`（2500，写入 answer 的 `b=AS`）、`max-audio-bitrate-kbps`、`max-tracks-per-peer`（8） |
| `subscriber` | `auto-subscribe`、`negotiation-timeout`（10s）、`adaptive-transcode`（true）、`transcode-min-bitrate-kbps`（150）、`downgrade-after-seconds`（4）、`upgrade-after-seconds`（12） |
| `forwarding` | `key-frame-min-interval`（500ms） |
| `session` | `idle-timeout`（45s）、`disconnect-timeout`（10s）、`max-peers-per-room`（100）、`max-rooms`（1000） |
| `speaker` | `enabled`、`interval`（300ms）、`threshold`（50）、`hold`（1.5s） |
| `recording` / `ingest` | 录制目录与格式（mkv）；接入超时、硬件解码、编码格式、媒体目录 |
| `motion` | `enabled`、`sample-fps`、`threshold`、`cooldown` |
| `translation` | `enabled`、`sidecar-url`（`ws://127.0.0.1:9108/v1/stream`）、`chunk-ms`（400） |
| `auth` | `secret`、`api-key`、`token-ttl` |
| `sip` | `enabled`、`local-ip`、`local-port`、`domain`、`username`、`password`、`video`、`answer-timeout`、`incoming-room` |

## 11. 实测结论（spike 与集成测试）

下面这些结论直接决定了设计，都有对应的测试（`src/test/java/.../spike`、`.../it`）：

| 结论 | 影响 |
|---|---|
| VP8、H264 编码帧和 Opus 注入转发全部可解码，零转码 | 默认走 FORWARD |
| 变换器中 `frame.drop()` 会引发关键帧风暴（6 秒约 15 个） | 服务端解码始终开启 |
| 发送端还挂着轨道时就 dispose injector，会把这个 sender 弄坏 | 切到转码时 injector 保留到切回转发（`retired`） |
| 切回转发的正确顺序：`replaceTrack(null)` → dispose 旧 injector → 新建 injector | `SendSlot.switchToForward` 按此实现 |
| 远端轨道直接给编码器时，H264 只有约 2–7 fps | 引入转码中继轨道（§4.3），恢复到约 28 fps |
| `toI420()` 不增加引用计数，对其 `release()` 会破坏解码帧，转码几乎断流 | `Frames.ownedI420()` |
| 两个工厂互相在原生回调里同步调用对方的连接会死锁（3 个及以上 m-line 时必现） | 原生回调只投递任务（§4.1） |

集成测试（`SfuIntegrationTest`，9 个用例，在真实 WebRTC 连接上运行，全部通过且多次复跑稳定）：

1. VP8 + Opus 零转码转发，分辨率保持 640×360；
2. H264 转发 → 按订阅者转码（300 kbps、分辨率减半）→ 切回转发；
3. 暂停、恢复、静音、离开；
4. 录制、快照（REST 和 WebSocket）、运动检测事件；
5. 用录制文件做外部流接入；
6. WHEP；
7. WHIP；
8. REST 统计与踢人；
9. **4 人混合编码（VP8/H264）互看 + 观众接收 4 路 + 中途有人离开 + 新人复用空闲 slot**；
10. Opus 发布、订阅者只接受 PCMU，服务端转码后订阅者能解码出声音。

SIP 回环测试（`SipBridgeIntegrationTest`，`src/sip-test/java`，仅在 sip profile 下编译）：测试内用 JAIN-SIP 起一个 UAS 扮演 PBX，以无注册模式外呼 `sip:1001@127.0.0.2:15092`，验证 INVITE/200/ACK、呼叫者音频送达 SIP 端、SIP 端音频作为发布轨道被房间其他人收到、`sipHangup` 发出 BYE 且参与者离开房间。

另外在 Chrome 中用 `index.html` 实测了：双端互通（VP8 640×360 30fps）、浏览器端切换转码（213×120 / 223 kbps）后切回原画、快照、房间录制、把录像接回房间、聊天、运动检测通知。

## 12. 构建与部署

```bash
# 仓库根产品 reactor（gateway + server）；JDK 17/21
mvn -DskipTests package          # 含 SIP 桥接；不需要 SIP 时加 -DskipSip
mvn -pl webrtc-sfu-module-java/webrtc-sfu-server -am test -Pno-native-tests
java -jar webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar \
  --sfu.ice.announced-ip=<公网IP>

# 完整前端在仓库的 webrtc-sfu-module-web（Vite + Vue）。开发时把 /ws 和 /api 代理到 8092。
cd webrtc-sfu-module-web
npm install
npm run dev                      # http://localhost:5173 ，测试页在 /demo/index.html
```

- 原生库按操作系统自动选择 classifier：windows-x86_64、linux-x86_64、linux-aarch64、macos-aarch64，都打包在 fat jar 中。
- 防火墙需要开放：HTTP/WS 端口（8092）、UDP `min-port`–`max-port`，SIP 启用时还有 SIP 端口。
- 公网部署：配置 `announced-ip`；对称 NAT 或企业网用户需要 TURN（`ice.client-servers`）。生产环境放在 TLS 反向代理之后（浏览器在非 localhost 下要求 HTTPS/WSS 才能采集）。
- 容量：转发路径只做内存拷贝，主要受网卡带宽限制；每一路转码都要额外运行一个软件编码器，开销远高于转发，转码多的场景可以开启 `hardware-acceleration`。尚未做压测，上线前建议用目标机型测一次（§13）。

## 13. 已知限制与路线图

- **SIP 桥接**已通过本地回环测试（§11），但**还没有和真实 FreeSWITCH 联调**，上线前需要在目标环境验证注册流程、对端 SDP 格式和 `c=` 地址。对端只支持 PCMU 时走的音频转码路径已由集成测试覆盖（Opus → PCMU，订阅端能解码）。
- 为让桥接在服务器上可用，对 `webrtc-sip-gateway` 做了三处修正：监听地址改为使用 `sfu.sip.local-ip`（原来写死按网卡名 “Intel(R) Wi-Fi 6 AX201” 查找 IP，服务器上找不到时监听点不会创建）；心跳改为发往配置的注册服务器，间隔 30 秒（原来写死 `192.168.11.100:5060`，且单位错误，实际是 30000 秒），无注册模式下不发心跳；unbind 时关闭心跳线程。另外 JAIN-SIP 依赖 log4j 1 的 API，sip profile 已加入 `log4j-over-slf4j` 做桥接。
- **压测**：功能和稳定性已由集成测试覆盖，但还没有做大规模并发压测（单机能承载多少路转发和转码）。
- **Simulcast**：当前用时间层（L1T3）加按订阅者转码来实现多档画质。如果需要空间层 simulcast，需要基于 RID 做多路接收和切换，列入下一阶段。
- **多节点级联**（对应旧的 `singleServerId` / `dispatch`）：`RoomEventListener` 和 `SignalingExtension` 已经留好扩展点，可以把“远端节点”建模成一个跟随房间轨道的 WHEP/WHIP 参与者来做级联，下一阶段实现。
- **音频混音（MCU）**：目前 SIP 和 WHEP 只跟随一个发布者，需要多方混音时可以在中继轨道的基础上加一个混音处理器。
- **AI 处理**：`VideoFrameProcessor` SPI 可以直接接入人脸、目标检测等模型；把处理后的画面回推到房间，可以复用转码中继的模式。
