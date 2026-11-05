# webrtc-sfu-server 开发指南

面向在本模块内改功能、修 bug、写测试的同学。架构原理以 [DESIGN.md](DESIGN.md) 为准，本文写「怎么动代码」。  
部署与日常操作见 [操作手册](../../../../docs/OPERATION.md)。

## 1. 模块定位

- 坐标 `com.mti.webrtc:webrtc-sfu-server:2.0.0-SNAPSHOT`；父级为 Spring Boot 3.4.1，挂在仓库根产品 reactor 下。
- 依赖 Central 上的 `dev.onvoid.webrtc:webrtc-java` / `webrtc-java-media` **0.20.0**（无本地 0.7 fork）。
- 默认 profile `sip`：编译 `src/sip/java`，依赖 `com.mti.webrtc:webrtc-sip-gateway`（同版本；从仓库根编时由 reactor 解析）。
- 入口：`com.mti.webrtc.sfu.SfuServerApplication`。

## 2. 源码布局

```text
src/main/java/com/mti/webrtc/sfu/
  SfuServerApplication.java
  rtc/          # 工厂、异步 SDP、SerialExecutor、SDP/帧工具
  room/         # RoomManager、Room、Peer、发布/订阅 Session
  forward/      # TrackForwarder、SendSlot、QualityRequest
  media/        # 录制、接入、快照、VideoFrameProcessor、运动检测
  interop/      # WHIP、WHEP、PublisherFollower
  signaling/    # WebSocket 协议 v2、SignalingExtension
  api/          # REST、ApiKey 过滤器
  auth/         # HMAC 令牌
  stats/        # 指标
  config/       # SfuProperties、application.yml 绑定
src/sip/java/.../sip/     # SipBridgeService 等（sip profile）
src/sip-test/java/...     # SIP 回环测试（sip profile）
src/test/java/.../it/     # 端到端集成测试
src/test/java/.../spike/  # 转发/转码探针
src/main/resources/
  application.yml
  static/                 # 内置测试页 + sfu-client.js（UMD 风格全局变量版）
```

改信令方法：优先改 `SignalingService`；SIP 等可选能力用 `SignalingExtension`，不要把可选依赖硬编进主路径。

## 3. 本地构建与运行

```bash
# 推荐：仓库根一次编齐（JDK 17/21）
cd <repo-root>
mvn -DskipTests package                          # 含 SIP
# mvn -DskipTests -DskipSip package              # 不含 SIP 桥接源码
java -jar webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar \
  --sfu.sip.enabled=true --sfu.sip.local-ip=127.0.0.1
```

IDE 直接跑 `SfuServerApplication` 时：

- 工作目录设为本模块根目录。
- 启用 SIP 时要先能编进 `src/sip/java`（Maven sip profile 或把该源码集加到 IDE）。
- 本机调试可在 Run Configuration 加 `--sfu.ice.announced-ip=127.0.0.1`。

配置类：`SfuProperties`，前缀 `sfu`。新增配置项时同步改 `application.yml` 与 [DESIGN.md §10](DESIGN.md)。

## 4. 开发时必须遵守的规则

这些来自 spike/集成测试（DESIGN §11），违反极易卡死或断流：

1. **禁止**在原生回调里同步调用另一个 PeerConnection / 工厂 API；只 `executor.execute(...)`。
2. **禁止**对 `NativeI420Buffer.toI420()` 的返回值直接 `release()`；用 `Frames.ownedI420(...)`。
3. 视频 sink **不要**在回调里拿会与 `addSink`/`removeSink` 交叉的 Java 锁。
4. 切回 FORWARD：`replaceTrack(null)` → dispose 旧 injector → 再新建；转码时 injector 先 `retired`，不要立刻 dispose。
5. 帧变换器不要 `frame.drop()`，否则关键帧风暴。
6. 视频转码输入用中继轨道（`acquireTranscodeTrack`），不要把远端轨道直接喂给 OpenH264。

每个 `Peer` 的状态变更都走该 Peer 的 `SerialExecutor`，不要在别的线程直接改 `SendSlot` / Session 可变字段。

## 5. 常见扩展点

| 需求 | 做法 |
|---|---|
| 新 WebSocket 方法 | 实现 `SignalingExtension`，注册为 Spring Bean；可在 `features()` 里声明能力开关 |
| 新 REST | `api` 包下 Controller；鉴权走现有 ApiKey 过滤器 |
| 服务端看帧（水印/检测） | 实现 `VideoFrameProcessor` Bean；注意采样率与线程池，帧已是 owned I420 |
| 跟随某发布者（导播） | 复用 `PublisherFollower`（WHEP/SIP 已用） |
| 改默认编码偏好 | `sfu.codecs.video` / `audio`；订阅侧偏好在 `WebRtcEngine.subscriber*Preferences` |

## 6. 测试

```bash
mvn test
# 只跑集成
mvn -Dtest=SfuIntegrationTest test
# SIP 回环（需 sip profile，默认除非 -DskipSip）
mvn -Dtest=SipBridgeIntegrationTest test
# 跳过 native
mvn test -Pno-native-tests
```

- `@Tag("native")` 的用例会真正起 PeerConnection，需本机加载 webrtc 原生库。
- 写新媒体路径测试时：用 `TestClient` 合成音视频；断言用 `awaitMore` 看**解码侧**计数，不要只看信令成功。
- 跨 PC 调用一律异步，参考 `ForwardSpikeTest`。

## 7. 与前端 / 内置页的关系

| 资源 | 位置 | 说明 |
|---|---|---|
| 产品前端 | `webrtc-sfu-module-web` | 开发主路径 |
| jar 内测试页 | `src/main/resources/static/` | `index.html` + `sfu-client.js`（挂到 `window.SfuClient`） |
| Web 模块 SDK | `webrtc-sfu-module-web/src/sdk/sfu-client.js` | ES module；能力应与 static 版对齐 |

协议字段变更时：同步改 `SignalingService`、两份 `sfu-client.js`、设计文档 §8，并跑集成测试。Web 侧 demo 可用 `node scripts/extract-demo.mjs` 从本模块 static 页同步。

**人物背景虚化**在浏览器端完成（分割 + 虚化后再 `publish`），本服务**不**参与画面改写，无需改 SFU 协议。实现步骤与架构见 [webrtc-sfu-module-web/README.md §5.5](../../../webrtc-sfu-module-web/README.md)。

## 8. 调试建议

- 日志：`logging.level.com.mti.webrtc.sfu=DEBUG`。
- 看某一路模式：`getStats` / `GET .../peers/{id}/stats` 中 slot 的 `mode`（FORWARD/TRANSCODE）、`codec`。
- ICE 不通：先查 `announced-ip`、UDP 端口范围、TURN；浏览器 `chrome://webrtc-internals`。
- 转码掉帧：确认走了中继轨道；查 OpenH264 日志是否仍出现极低 input framerate。
- 多人卡死：抓线程栈，看是否有线程堵在原生回调里等 Future。

## 9. 发布产物

- `mvn package` → `target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar`（fat jar，含各 OS classifier 的 native）。
- OS classifier 由 profile 选择：`windows-x86_64` / `linux-x86_64` / `linux-aarch64` / `macos-aarch64`。
