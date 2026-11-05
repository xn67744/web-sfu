# webrtc-sfu-module-java

Java 侧模块，统一使用 **webrtc-java / webrtc-java-media 0.20.0**（Maven Central）。

| 子目录 | 角色 | 文档 |
|---|---|---|
| **webrtc-sfu-server** | 现行 SFU 2.0 | [docs/README.md](webrtc-sfu-server/docs/README.md) |
| **webrtc-sip-gateway** | SIP 信令库 | [README.md](webrtc-sip-gateway/README.md) |
| webrtc-sip-gateway-demo | 网关独立演示 | [README.md](webrtc-sip-gateway-demo/README.md) |
| webrtc-demo | 历史 SFU / JavaFX（已用 0.20.0，非产品路径） | [webrtc-demo/README.md](webrtc-demo/README.md) |

Android 客户端在仓库旁路模块 [`webrtc-sfu-module-android`](../webrtc-sfu-module-android/README.md)（Gradle，不进本目录 Maven reactor）。历史上的 `easysip-master` 已移除，请勿再 vendoring JAIN-SIP / RestComm 源码。

仓库总览与操作手册：

- [../../README.md](../../README.md)
- [../../docs/OPERATION.md](../../docs/OPERATION.md)

## 构建

```bash
# 产品（仓库根）：gateway + server + sip-demo
mvn -DskipTests package

# 本目录：上述 + webrtc-demo
cd webrtc-sfu-module-java
mvn -DskipTests package
```

Native 由 `webrtc-java-media` 的 platform classifier 提供（如 `windows-x86_64`）。
