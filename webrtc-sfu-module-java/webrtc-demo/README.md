# webrtc-demo

历史演示工程，依赖已对齐 **webrtc-java / webrtc-java-media 0.20.0**。  
**产品请使用 `webrtc-sfu-server` + `webrtc-sfu-module-web`。**

| 子模块 | 说明 |
|---|---|
| `webrtc-demo-api` | 旧信令/业务 API 与 PeerConnection 封装 |
| `webrtc-demo-javafx` | JavaFX 桌面演示 |
| `webrtc-sfu` | 历史 SFU（多工厂、旧协议），仅对照 |

| | 本目录 `webrtc-sfu` | 产品 `webrtc-sfu-server` |
|---|---|---|
| 底座 | 0.20.0 | 0.20.0 |
| 架构 | 多工厂、旧消息 | 单工厂、协议 v2、编码帧转发 |
| 维护 | 对照 / 实验 | 现行产品 |

```bash
cd webrtc-sfu-module-java
mvn -pl webrtc-demo -am -DskipTests package
```

操作与部署请看仓库 [docs/OPERATION.md](../../../docs/OPERATION.md)。
