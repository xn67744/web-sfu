# webrtc-sfu-module-android

Android 客户端：进 **MTI SFU** 开会，并可经 SFU **SipBridge** 当话机外呼/挂断。信令协议与 Web 一致（**v2**）。

| 项 | 说明 |
|---|---|
| 模块 | `sfu-sdk`（协议 + WebRTC）、`sip-ua`（直连 SIP 骨架）、`app`（演示） |
| 最低 SDK | 24 |
| WebRTC | Maven `io.getstream:stream-webrtc-android:1.3.8`（`org.webrtc` API） |
| 直连 SIP | Maven `javax.sip:android-jain-sip-ri:1.3.0-91`（**不** vendoring NIST 源码） |
| 产品对接 | `webrtc-sfu-server` WebSocket `/ws`；话机走 `sipCall` / `sipHangup` |

仓库总览：[../README.md](../README.md) · 操作手册：[../docs/OPERATION.md](../docs/OPERATION.md) · 协议：[DESIGN.md](../webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md)

---

## 1. 与 Web SDK 对照

| Web (`sfu-client.js`) | Android (`SfuClient`) |
|---|---|
| `connect` / `leave` | `connect` / `leave` |
| `publish(stream)` | `publish(listOf(track to source))` |
| `request(method, data)` | `request(method, JSONObject)` |
| `sipCall` / `sipHangup` | 同名 |
| `setTranslation(peerId, sourceLang, targetLang)` | 同名 |
| 事件 `track` / `sipState` | `Listener.onTrack` / `onSipState` |
| 事件 `translation`（字幕） | `Listener.onEvent("translation", data)` |

双 PeerConnection：发布端 client offer；订阅端 server offer + mid→轨映射。

---

## 2. 开会 vs 话机

```text
开会：App → SfuClient → WS v2 → SFU → 其他 Peer
话机：App → SfuClient.sipCall → SFU SipBridge → webrtc-sip-gateway → PBX
直连 SIP（骨架）：App → SipUa → android-jain-sip-ri → PBX（无完整 RTP；媒体优先走 SFU 桥）
```

软电话主路径与浏览器相同：先入会，再 `sipCall`（需服务端 `sfu.sip.enabled=true`）。  
`sip-ua` 仅提供 REGISTER / 收 INVITE 骨架，便于对接 PBX；**不要**再拷贝 RestComm / easysip 源码树。

---

## 3. 构建与运行

1. 用 **Android Studio**（或本目录 `gradlew`）打开 `webrtc-sfu-module-android/`。
2. 先启动 SFU（默认 `8092`），模拟器访问宿主机用 `ws://10.0.2.2:8092/ws`；真机填局域网 IP。
3. Run `app`；Join → Publish A/V；SIP 号码 + SIP Call。

```bash
cd webrtc-sfu-module-android
# 若已配置 Android SDK：
./gradlew :app:assembleDebug
```

本模块**不**加入仓库根 Maven reactor。

---

## 4. 上游与许可证

| 资源 | 用途 |
|---|---|
| [nzery/easysip](https://github.com/nzery/easysip) | 历史参考（2018 Android SIP+WebRTC 示例）；**已从本仓库删除** |
| [RestComm/restcomm-android-sdk](https://github.com/RestComm/restcomm-android-sdk) | AGPL；**不**作为产品依赖 |
| [usnistgov/jsip](https://github.com/usnistgov/jsip) / Maven `android-jain-sip-ri` | Android 包名前缀的 JAIN-SIP RI |
| Stream WebRTC Android | 维护中的 `org.webrtc` AAR |

服务端 SIP 库仍是 [`webrtc-sip-gateway`](../webrtc-sfu-module-java/webrtc-sip-gateway/README.md)（桌面 `jain-sip-ri`，非 android 前缀）。
