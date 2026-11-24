---
name: recon-3d-realtime
overview: 新增 Python GPU 侧车 recon-sidecar：以 WHEP 订阅房间内指定发布者的视频流，实时重建点云/场景并离屏渲染，再通过 WHIP 把 3D 画面作为一路视频轨发布回房间，使 Web 与 Android 都能在主画面直接观看；同时补齐 SFU 控制入口、令牌鉴权、自动清理、前端 3D 控制面板，以及 Android 端内参与 ARCore 位姿上报。按「单路闭环 → 多路接入与同步 → 多视角融合 → 质量升级」分阶段交付。
todos:
  - id: branch-scaffold
    content: 创建 feature/recon-3d 分支与 recon-sidecar 骨架、配置、依赖与 Windows 启动脚本
    status: completed
  - id: feasibility
    content: 用录制视频完成拉流落帧、COLMAP 导出与 MASt3R/VGGT 离线重建，产出可行性结论
    status: completed
    dependencies:
      - branch-scaffold
  - id: ingest-keyframe
    content: 实现 WHEP 拉流、关键帧筛选、有界队列与接收指标
    status: completed
    dependencies:
      - branch-scaffold
  - id: render-publish
    content: 实现离屏点云渲染与 WHIP 视频轨发布，先用合成点云验证
    status: completed
    dependencies:
      - branch-scaffold
  - id: reconstructor
    content: 实现在线重建适配器、增量点云与跟丢重定位状态机
    status: completed
    dependencies:
      - feasibility
      - ingest-keyframe
  - id: sfu-recon
    content: 服务端 recon 模块：配置、令牌权限、REST、信令扩展、生命周期与 WHIP 元数据，用 [skill:lsp-code-analysis] 校验引用
    status: completed
    dependencies:
      - branch-scaffold
  - id: web-recon-ui
    content: 前端控制卡片、3D 轨识别置顶与状态展示，用 [skill:playwright-cli] 验证
    status: completed
    dependencies:
      - render-publish
      - sfu-recon
  - id: android-ar
    content: Android 内参上报与 ARCore 位姿可选接入，验证 ARCore 与 WebRTC 相机共享方案
    status: completed
    dependencies:
      - branch-scaffold
  - id: multi-view-fusion
    content: 多路接入、接收时间对齐、共享锚点或外参标定与融合首版
    status: completed
    dependencies:
      - reconstructor
      - android-ar
  - id: gpu-deploy
    content: 容器化、GPU 服务器部署、并发与延迟压测、文档与阶段验收
    status: completed
    dependencies:
      - reconstructor
      - render-publish
      - sfu-recon
---

## 产品概述

在现有 WebRTC SFU 房间内新增「实时 3D 重建」能力：房主或管理员指定任意一路或多路客户端视频流，由独立的 GPU 侧车实时重建 3D 场景，再把这套 3D 场景离屏渲染成一路普通视频轨发布回房间，Web 与 Android 端都可在主画面直接观看，不需要各自实现 3D 渲染。

## 核心功能

- **目标选择与启停**：在房间内按发布者选择一路或多路视频作为输入，支持手机、无人机两种模式，支持开始、停止与状态查询。
- **单路在线重建**：侧车以 WHEP 订阅目标流，做关键帧筛选、位姿估计与增量点云构建，场景随时间逐步「长出」。
- **多路同场景融合**：多机位同时接入，按侧车接收时间做近似同步，结合 ARCore 位姿或共享锚点、人工外参标定完成统一坐标下的融合。
- **服务端渲染与回推**：点云与地面网格经离屏渲染为 640×360 至 1280×720 视频，通过 WHIP 作为独立发布者进入房间，前端识别为 3D 轨并自动置顶主画面，带「3D」角标。
- **状态可视化**：跟踪中、丢失、重定位、子图新建，以及点数、输入输出帧率、显存占用、端到端延迟。
- **生命周期与鉴权**：发布者离开、房间销毁、主动停止时自动清理会话；侧车与 SFU 之间使用 HMAC 令牌，过期或越权直接拒绝。
- **Android 配合**：发布时上报相机内参（焦距、主点、传感器尺寸），可选接入 ARCore 上报位姿；App 内可观看 3D 轨。
- **运维能力**：REST 启停接口、结构化日志与指标、GPU 服务器容器化部署、多实例与多卡扩展。

## 视觉与体验

主画面出现一路持续增长的 3D 点云场景：相机视锥与轨迹线可见，顶部显示跟踪状态徽标，视角可自动跟随或固定；未开启 3D 时与普通视频会议完全一致。控制入口放在「更多」面板的卡片内，包含目标流选择、场景模式、开始/停止按钮与实时指标，误操作可一键停止并恢复原主画面。

## 一、技术栈

- **侧车**：Python 3.11 虚拟环境，PyTorch 2.x + CUDA 12.x，aiortc（WHEP 订阅 + WHIP 发布），FastAPI + uvicorn，numpy、opencv-python，moderngl 离屏渲染（失败时回退 numpy 软件点光栅化），pydantic 配置。
- **重建器**：MASt3R-SLAM 为首选，VGGT 滑窗为备选，两者置于统一 `Reconstructor` 接口后；离线阶段用 COLMAP/GLOMAP 做质量基线。
- **SFU**：沿用 Spring Boot 3.4 + Java 17 兼容（本机用 JDK 21 构建），只做增量扩展：新增 `recon` 包、`SignalingExtension` 方法、`SfuProperties.Reconstruction` 配置，不改动转发核心。
- **前端**：Vue 3 + Vite（纯 JS），复用 `useSession.js` 与 `sfu-client.js`；本方案不需要 three.js（3D 由服务端渲染成视频）。
- **Android**：Kotlin + Camera2 现有管线；阶段 A 只读 `CameraCharacteristics` 上报内参，阶段 B 引入 ARCore 并解决相机共享。

## 二、对指导文档的修正（重要）

| 文档原方案 | 问题 | 本方案调整 |
| --- | --- | --- |
| 浏览器直连侧车 WS 渲染点云 | 与用户「推送到主画面」目标不符，Android 无法复用，且需新增 three.js 与第二套鉴权 | 改为侧车「WHEP 订阅 + WHIP 发布」，产物是一路视频轨，所有端零改造观看 |
| 假定 WSL2 环境 | 本机 WSL2/Docker 均未安装 | 本地改用 Windows 原生 Python 3.11 venv + CUDA 轮子；GPU 服务器再用 Docker + NVIDIA Runtime |
| 单目点云直接输出到前端 | 无法进主画面，且断线重连复杂 | 侧车内部维护点云，对外只输出渲染帧；点云协议保留为可选全量快照接口 |
| 多路视为简单并列 | ARCore 世界系每机独立，RTP 时间戳跨发布者不可比 | 拆成三步：多路接入与时间对齐 → 位姿/外参统一 → 稠密融合，先保证可用再提精度 |
| 阶段 5 才改 SFU | 需要令牌、启停、生命周期与 WHIP 元数据，无法再往后拖 | 提前为独立小阶段，只增不改：配置类、信令扩展、令牌权限、WHIP metadata 参数 |
| 未提 WHEP DELETE 鉴权缺口 | 现有 `DELETE /whep/{room}/{peerId}` 未校验令牌 | 顺带补齐鉴权，属安全加固 |
| 8GB 显存按单路设计 | 多路会 OOM | 明确降级顺序：分辨率 → 关键帧率 → 重建窗口 → 点数上限；单卡默认只跑 1 路真实重建，多路走低分辨率与分时 |


## 三、总体架构

```mermaid
flowchart LR
  A[手机/无人机/浏览器 发布者] -->|WHIP 或 WebRTC| B[Java SFU 房间]
  B -->|WHEP 订阅指定 peerId| C[recon-sidecar 订阅器]
  C --> D[关键帧筛选 2-5 fps]
  D --> E[在线重建 MASt3R-SLAM / VGGT]
  E --> F[增量点云与位姿地图]
  F --> G[离屏渲染 10-15 fps]
  G -->|WHIP 发布 3D 视频轨| B
  B -->|普通视频轨| H[Web 主画面]
  B -->|普通视频轨| I[Android 主画面]
  J[前端控制卡片] -->|startReconstruction / stopReconstruction| B
  B -->|REST + HMAC| C
```

## 四、关键实现决策

1. **取流方式**：复用现有 `WhepService`（`POST /whep/{room}?peerId=`，201 + SDP，Bearer 令牌），侧车用 aiortc 建 recvonly 连接。该接口只支持完整 SDP 交换，aiortc 在 `setLocalDescription` 后等待 ICE 收集完成即可，需配置 3 秒收集超时。
2. **回推方式**：复用 `WhipService`（`POST /whip/{room}`），侧车用自定义 `VideoStreamTrack` 输出渲染帧，VP8 编码，1 路视频轨；发布者以独立 peer 入房，天然被转发、录制、快照复用。
3. **身份识别**：给 WHIP 增加可选 `meta` 查询参数写入 `Peer.metadata`（如 `kind=reconstruction, targetPeerId, sessionId`），前端据此识别 3D 轨并置顶，同时在成员列表标记/过滤侧车自身。这是对 `WhipService.publish` 与控制器的最小增量。
4. **渲染路径**：优先 moderngl 独立上下文 + 点精灵着色器（Windows 走 WGL，Linux 走 EGL），失败回退 numpy 深度排序点光栅化；两档分辨率 640×360 与 1280×720，帧率 10–15 fps，编码码率 1.5–2.5 Mbps。
5. **重建抽象**：`Reconstructor.add_keyframe()` 返回 `Update(pose, new_points, colors, tracking, replaced_chunks)`；MASt3R-SLAM 需写流式适配器，VGGT 走滑窗 + 窗口间位姿对齐，二者共用同一输出结构。
6. **多路融合**：每路独立 WHEP 会话与重建线程，融合协调器以 `recv_time` 做时间窗配对（±100 ms）；坐标统一优先用 ARCore 共享锚点，其次用重叠关键帧的相似变换 + ICP 对齐，最后退回人工外参；融合结果只进主地图，子地图整块替换。
7. **鉴权**：`TokenService` 增加 `RECONSTRUCT` 权限与 `scope` claim；SFU 调侧车 REST 时带短 TTL 的 HS256 令牌，侧车用同一 `sfu.auth.secret` 验签；前端不直连侧车。
8. **生命周期**：`ReconstructionService implements RoomEventListener`，在 `onPeerLeft`、`onTrackUnpublished`、`onRoomClosed` 关闭会话；侧车重启后由 SFU 心跳探测并对前端广播状态。
9. **UI 识别与降级**：3D 轨默认可选自动置顶；若侧车掉线，SFU 广播 `reconstruction` 状态事件，前端提示并恢复原主画面，不阻塞会议。

## 五、性能与容量

- 单路目标链路预算：采集到 SFU 约 100 ms，解码约 50 ms，重建每个关键帧 300–800 ms（8 GB 显存、512–640 长边），渲染加编码约 100 ms，端到端约 1–2 秒，属准实时。
- 侧车线程模型：asyncio 接收 → 有界队列（长度 8，满则丢最旧）→ 单 GPU 工作线程 → 渲染/发布线程，任何环节不阻塞接收。
- 8 GB 显存基线：输入长边 512–640、关键帧 2–5 fps、点数上限 50 万–100 万；OOM 时按「降分辨率 → 降关键帧率 → 缩重建窗口 → 降点数」顺序自动降级并在状态里上报。
- 单卡并发：默认 1 路真实重建 + 1 路低分辨率辅助机位；多路融合建议在 24 GB 以上显卡或分机部署。
- SFU 侧新增开销仅为 1 路视频轨转发与少量 REST 调用，对现有容量影响可忽略。

## 六、资源更好的服务器适配

- 侧车容器化：`Dockerfile`（CUDA 基础镜像 + PyTorch）与 `docker-compose.yml`，模型权重挂载卷，`CUDA_VISIBLE_DEVICES` 选择 GPU。
- 同一台机器部署时侧车用 `127.0.0.1` 访问 SFU；分离部署时配置 `sfu.ice.announced-ip`、公网 UDP 端口段与防火墙，必要时启用 TURN。
- 多实例：按 GPU 维度起多个侧车副本，SFU 配置 `sidecar-base-urls` 列表做轮询与健康检查；会话带 `gpu_id` 便于观测。
- 大场景：关键帧与点云分块落盘、可选对象存储导出（PLY/COLMAP/3DGS 训练集），便于离线精修。

## 七、目录结构

```
recon-sidecar/                                  # [NEW] 独立侧车工程
├── pyproject.toml / config.yaml / README.md
├── Dockerfile / docker-compose.yml / .env.example
├── scripts/setup_windows.ps1                    # 创建 Python 3.11 venv、装 CUDA torch、自检
├── scripts/run_dev.ps1 / dump_frames.py / export_colmap.py
├── src/recon/
│   ├── main.py                                  # FastAPI 入口：REST + 指标
│   ├── config.py / auth.py                      # pydantic 配置、HMAC 验签
│   ├── ingest/base.py / whep_source.py / video_file_source.py
│   ├── pipeline/keyframe.py / session.py / fusion.py / state.py
│   ├── reconstruct/base.py / mast3r_slam.py / vggt_window.py / synthetic.py / offline_dump.py
│   ├── render/base.py / gl_splat.py / numpy_splat.py / scene.py
│   ├── publish/video_track.py / whip_publisher.py
│   └── output/protocol.py / metrics.py
└── tests/                                       # 关键帧、协议、令牌、端到端回放
docs/RECON-3D.md                                 # [NEW] 架构、运行、排障、验收
docs/feasibility.md                              # [NEW] 阶段 2 可行性结论

webrtc-sfu-module-java/webrtc-sfu-server/src/main/java/com/mti/webrtc/sfu/
├── recon/ReconstructionService.java             # [NEW] 会话编排、REST 调用、生命周期
├── recon/ReconstructionExtension.java           # [NEW] startReconstruction 等信令方法
├── recon/SidecarClient.java                     # [NEW] HTTP + 令牌 + 健康检查
├── config/SfuProperties.java                    # [MODIFY] 新增 Reconstruction 配置组
├── auth/TokenService.java                       # [MODIFY] RECONSTRUCT 权限与 scope
├── api/WhipWhepController.java                  # [MODIFY] WHEP DELETE 补鉴权、WHIP 增加 meta 参数
├── interop/WhipService.java                     # [MODIFY] 透传 metadata
└── src/main/resources/application.yml           # [MODIFY] sfu.recon.* 配置

webrtc-sfu-module-web/src/
├── composables/useRecon.js                      # [NEW] 启停、状态订阅、目标选择
├── components/ReconControlCard.vue              # [NEW] 更多面板内的控制卡片
├── components/VideoTile.vue                     # [MODIFY] 3D 角标与来源标识
├── views/Room.vue                               # [MODIFY] 卡片挂载、3D 轨自动置顶
├── composables/useSession.js                    # [MODIFY] recon 状态、peer metadata 过滤
└── sdk/sfu-client.js                            # [MODIFY] 新信令方法封装

webrtc-sfu-module-android/
├── app/build.gradle.kts                         # [MODIFY] 引入 ARCore 依赖与可选标记
├── app/src/main/java/.../RoomActivity.kt        # [MODIFY] 内参采集、位姿上报、3D 轨展示
├── app/src/main/java/.../camera/CameraIntrinsics.kt   # [NEW] Camera2 焦距/传感器尺寸
├── app/src/main/java/.../arcore/ArCoreCapture.kt      # [NEW] ARCore 帧桥接或共享相机
├── app/src/main/java/.../arcore/PoseReporter.kt       # [NEW] 位姿按 10 Hz 上报
└── sfu-sdk/src/main/java/.../SfuClient.kt       # [MODIFY] join metadata、位姿信令
```

## 八、关键接口

侧车 REST：`POST /v1/sessions`（body：room、targetPeerId、mode、sources、intrinsics、autoPin）返回 sessionId 与状态；`DELETE /v1/sessions/{id}`；`GET /v1/sessions/{id}` 返回 tracking、fps、points、gpuMemMb、dropped、latencyMs；`GET /healthz`、`GET /metrics`。

重建器接口：`init(intrinsics)`、`add_keyframe(frame) -> Update`、`close()`；`Update` 含 `pose_wc`、`new_points`、`new_colors`、`tracking`、`replaced_chunks`。

信令：`startReconstruction {peerId, mode, autoPin}`、`stopReconstruction {sessionId}`、`reconstructionStatus {sessionId}`，加入响应 `features.reconstruction=true`，服务端通知 `reconstruction` 携带 tracking、points、fps、error。

## 九、测试与可观测性

- 单元测试：关键帧筛选、令牌验签、协议编解码、降级策略。
- 回放测试：用录制视频走 `video_file_source → 重建 → 渲染 → WHIP` 全链路，断言收到递增帧与稳定码率。
- 端到端：单机 SFU + 侧车 + 浏览器发布者，验证启动、置顶、停止、发布者离开自动清理。
- 指标：输入/处理/发布帧率、队列长度、丢帧数、显存、点数、端到端延迟；日志按 sessionId 打点，GPU 与渲染异常单独告警。
- 压测：连续 30 分钟运行观察显存是否单调上涨；2 路机位下记录显存与延迟曲线。

## Agent Extensions

### Skill

- **lsp-code-analysis**
- Purpose: 在改动 `WhipService`、`WhipWhepController`、`TokenService` 等共享文件前做符号引用与调用链分析，确认无回归风险
- Expected outcome: 输出受影响的调用点清单，作为增量改动的边界依据
- **playwright-cli**
- Purpose: 端到端验证 Web 端「开始 3D 重建 → 3D 轨置顶主画面 → 停止恢复」流程
- Expected outcome: 自动化截图与断言结果，作为阶段验收证据

### SubAgent

- **code-explorer**
- Purpose: 在 Android 侧与前端侧定位相机管线、信令字段与房间布局的精确改动点
- Expected outcome: 明确文件与行号级改动清单，避免误改现有会议逻辑