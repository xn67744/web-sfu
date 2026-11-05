# easysip-master（参考）

第三方 / 上游 SIP 相关源码树（含大量 `javax.sip` / NIST 实现衍生代码），用作实现 `webrtc-sip-gateway` 时的参考材料。

## 与产品的关系

| 组件 | 关系 |
|---|---|
| webrtc-sip-gateway | 实际被 SFU 依赖的精简信令库 |
| 本目录 | 参考与历史来源，**不要**当作 SFU 的运行依赖直接编译进产品 |

现行 SIP 桥接开发请改 `webrtc-sip-gateway`，并在 SFU 的 `SipBridgeService` 侧联调。

若本目录仍带 Android/Gradle 痕迹，那是上游工程结构，与当前 Spring Boot SFU 无直接对应关系。
