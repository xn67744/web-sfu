# 文档索引

| 文档 | 读者 | 内容 |
|---|---|---|
| [../README.md](../README.md) | 全员 | 产品总览、架构、快速部署 |
| [MTI-SFU使用手册.docx](MTI-SFU使用手册.docx) | 最终用户 / 实施 / 运维 | **使用手册（图文版）**：43 页、25 张界面截图，逐功能说明（大厅、会中操作、布局、虚化、共享、录制、影院、手机端、翻译、SIP、排障） |
| [USER-GUIDE.md](USER-GUIDE.md) | 最终用户 / 实施 | 使用手册的 Markdown 版，内容与 docx 一致，便于网页查看与检索 |
| [screenshots/](screenshots) | 文档维护者 | 手册引用的 25 张界面截图（桌面 1440×900 / 手机 390×844） |
| [OPERATION.md](OPERATION.md) | 运维 / 测试 / 使用方 | **操作手册**：安装、开会、影院、虚化、WHIP、排障 |
| [部署文档/首次部署-Ubuntu22.04.md](部署文档/首次部署-Ubuntu22.04.md) | 运维 / 实施 | **首次部署（非 Docker）**：Ubuntu 22.04、跳过 SIP、翻译 + 3D sidecar、systemd、Nginx |
| [部署文档/](部署文档/) | 运维 | 部署文档索引 |
| [TRANSLATION.md](TRANSLATION.md) | 研发 / 运维 | **实时翻译**：架构、信令对接、GPU sidecar 部署 |
| [../webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md](../webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md) | 研发 | 服务端架构与协议 v2 |
| [../webrtc-sfu-module-java/webrtc-sfu-server/docs/DEVELOPER.md](../webrtc-sfu-module-java/webrtc-sfu-server/docs/DEVELOPER.md) | 研发 | 服务端如何改代码、测、避坑 |
| [../webrtc-sfu-module-web/README.md](../webrtc-sfu-module-web/README.md) | 前端研发 | Vue 前端、SDK、虚化/影院实现说明 |
| [../webrtc-sfu-module-android/README.md](../webrtc-sfu-module-android/README.md) | Android 研发 | 进房开会 + SFU 话机（协议 v2） |
| [../webrtc-sfu-module-java/README.md](../webrtc-sfu-module-java/README.md) | 研发 | Java 模块聚合说明 |

运行时底座：**webrtc-java / webrtc-java-media 0.20.0**（Maven Central）。本地不再保留 0.7 fork / `webrtc-sfu-lib`。
