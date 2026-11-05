# webrtc-sip-gateway

基于 JAIN-SIP 的 SIP 信令客户端库，供 SFU 的 `SipBridgeService` 做注册、外呼、接听、挂断。本模块**不负责 RTP 媒体**；媒体由 SFU 侧 WebRTC PeerConnection 完成。

| 项 | 说明 |
|---|---|
| 坐标 | `com.mti.webrtc:webrtc-sip-gateway:2.0.0-SNAPSHOT` |
| 源码级别 | Java 8（可用 JDK 17/21 编译） |
| 主要依赖 | `javax.sip:jain-sip-ri`、`slf4j-api`、Lombok 1.18.36（provided） |
| 使用方 | `webrtc-sfu-server`（Maven profile `sip`，默认开启） |
| 父工程 | 仓库根 `pom.xml`（`com.mti.webrtc:webrtc-sfu`） |

仓库总览见根 [README.md](../../../README.md)；启用步骤见 [操作手册 §7](../../../docs/OPERATION.md)。  
SFU 侧 SIP 行为见 [DESIGN.md §6.2](../webrtc-sfu-server/docs/DESIGN.md)。

---

## 1. 在整体中的位置

```text
浏览器 sipCall / REST /api/rooms/{id}/sip
        ↓
SipBridgeService（SFU）
        ↓  JainSipClient.call / register / …
webrtc-sip-gateway（本库：SIP 信令）
        ↓
FreeSWITCH / 其他 SIP UA
        ↑
同一呼叫的 WebRTC SDP 由 SFU PeerConnection 生成，经本库塞进 INVITE/200
```

---

## 2. 源码结构

```text
src/main/java/sipserver/com/core/
  sip/server/
    JainSipClient.java          # 栈生命周期、bind、register、call
    JainSipJob / JobManager     # 异步任务状态机
    JainSipMessageBuilder       # INVITE/REGISTER 等
    listener/
      JainSipClientListener     # 注册、打开、消息回调
      JainSipCallListener       # 振铃、应答、挂断、失败
  sip/parameter/param/          # RCDevice / RCConnection 等参数键
  sip/exceptions/
```

SFU 关心的入口一般是：

- `JainSipClient.open(localIp, configuration, listener)`
- `register` / `call` / `disconnect` / `close`
- Listener 上的 `onClientOpenedReply`、`onRegisterReply`、`onCall*`、`onCallArrivedEvent`

---

## 3. 构建与安装

推荐在**仓库根**一次编齐（reactor 会先编本库再编 SFU）：

```bash
mvn -DskipTests package
```

单独安装本库：

```bash
mvn -f webrtc-sfu-module-java/webrtc-sip-gateway/pom.xml install
```

无 SIP 时在根目录加 `-DskipSip`，server 不编入桥接源码，但仍会编译本库（它在产品 reactor 内）。本库不发布到 Central。

---

## 4. 配置约定（由 SFU 注入）

| 键（`RCDevice.ParameterKeys`） | 含义 |
|---|---|
| `SIGNALING_DOMAIN` | 注册服务器 `host:port`；空字符串 = 不注册 |
| `SIGNALING_USERNAME` / `PASSWORD` | 摘要认证 |
| `SIGNALING_LOCAL_PORT` | 本地 SIP 端口 |
| `SIGNALING_SECURE_ENABLED` | TLS 与否 |

SFU 侧对应 `sfu.sip.*`。无注册模式呼叫号码须为完整 URI，例如 `sip:1001@127.0.0.2:15092`。

---

## 5. 相对上游的修正（本仓库已改）

1. **监听地址**：优先使用 `open(localIp, …)` 传入的 IP，不再写死按「Intel Wi-Fi…」网卡名查找。
2. **心跳**：发往配置的 registrar；间隔按**秒**；无 registrar 时不启心跳；`unbind` 时关闭线程。
3. 与 SFU 配合：classpath 使用 `log4j-over-slf4j`（在 server 的 sip profile 中声明），避免 JAIN-SIP 缺 log4j 1 API。
4. 依赖精简：去掉 Hutool / Guava / servlet / log4j1 绑定，只保留 jain-sip + slf4j-api + lombok。

---

## 6. 开发与调试

- 单独验证信令：可用 [webrtc-sip-gateway-demo](../webrtc-sip-gateway-demo/README.md)。
- 与 SFU 联调：开 `sfu.sip.enabled=true`，看 `SipBridgeService` 日志与 `sipState` 通知。
- 抓包：Wireshark 过滤 `sip`；确认 Contact/`c=` 是否为对端可达地址。
- 媒体问题优先查 SFU 的 SDP/`announced-ip`，不要在本库里拼 RTP。

### 测试

本模块本身几乎无单测。SFU 侧 `SipBridgeIntegrationTest` 用进程内 UAS 回环验证 INVITE/200/BYE 与双向音频，不依赖本 demo。

---

## 7. 移动端话机

Android 开会/话机客户端见 [`webrtc-sfu-module-android`](../../webrtc-sfu-module-android/README.md)。  
**推荐**：手机入会后调用 SFU 的 `sipCall` / `sipHangup`（与浏览器相同），由本库在服务端发 SIP；**不要**在 App 内 vendoring JAIN-SIP / RestComm 源码。若需直连 PBX，仅通过 Maven `javax.sip:android-jain-sip-ri` 引用官方 Android 构建。

## 8. 限制

- 面向「SIP 信令 + 对端 WebRTC 媒体」场景；不是完整 PBX。
- 与真实 FreeSWITCH 的注册/SDP 细节需在目标环境验证。
- 线程模型、Job 状态机较陈旧；改动时保持与 `SipBridgeService` 回调约定兼容。
