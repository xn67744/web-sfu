# 实时 3D 重建（recon-sidecar）

在现有 WebRTC SFU 房间内，把一路或多路发布者的画面交给独立的 GPU 侧车重建，再把渲染结果作为
普通视频轨发布回房间。Web 与 Android 都只需要看一路普通视频，不需要 three.js 或 ARCore 渲染。

## 1. 数据流

```mermaid
flowchart LR
  A[手机/无人机/浏览器 发布者] -->|WHIP 或 WebRTC| B[Java SFU]
  B -->|WHEP 订阅 peerId| C[recon-sidecar]
  C --> D[关键帧筛选 2-5 fps]
  D --> E[重建器 MASt3R-SLAM / VGGT / synthetic]
  E --> F[增量点云 + 位姿]
  F --> G[离屏渲染 960x540 @ 12 fps]
  G -->|WHIP 发布 recon-&lt;session&gt;| B
  B -->|普通视频轨| H[Web 主画面]
  B -->|普通视频轨| I[Android 主画面]
  J[前端 3D 卡片 / Android] -->|startReconstruction / stopReconstruction| B
  B -->|REST + HMAC| C
```

侧车以 `recon-<sessionId>` 入房，并在 `meta` 中声明 `kind=reconstruction,session=...,target=...`；
前端和 Android 据此把这一轨识别为 3D 画面、自动置顶并显示「3D」角标，同时把侧车从成员列表过滤掉。

## 2. 运行

### 2.1 本地开发：Windows / Linux（无 GPU 也能跑通链路）

Windows：

```powershell
cd recon-sidecar
powershell -ExecutionPolicy Bypass -File scripts/setup_windows.ps1
$env:RECON_SOURCE__KIND = 'tick'
$env:RECON_RECONSTRUCTOR__KIND = 'synthetic'
$env:RECON_PUBLISH__ENABLED = 'true'
powershell -ExecutionPolicy Bypass -File scripts/run_dev.ps1
```

Linux（Ubuntu 24.04+，系统自带 Python 3.12）：

```bash
cd recon-sidecar
bash scripts/setup_linux.sh --install-deps       # sudo 装 python3-venv/ffmpeg/libgl1/libegl1
RECON_SOURCE__KIND=tick RECON_RECONSTRUCTOR__KIND=synthetic RECON_PUBLISH__ENABLED=true \
  bash scripts/run_dev.sh
# 无 GPU：bash scripts/setup_linux.sh --cpu   （只要合成点云可加 --skip-torch）
# 热重载：bash scripts/run_dev.sh --reload
```

- `tick` 源不需要真实发布者，合成点云也能验证「渲染 → WHIP → SFU → 前端」。
- 真实取流用默认 `source.kind=whep`，需要房间里有正在发布的 peer。

### 2.2 GPU 服务器（Docker）

```bash
cd recon-sidecar
cp .env.example .env      # 填 RECON_AUTH_SECRET / RECON_SFU__BASE_URL / RECON_ANNOUNCED_IP
mkdir -p models data      # models 挂载权重；data 可放导出的 PLY/COLMAP
docker compose up -d --build
curl http://127.0.0.1:9200/healthz
```

前提：宿主机安装 NVIDIA Container Toolkit，`nvidia-smi` 可用。`RECON_SFU__BASE_URL` 默认
`http://host.docker.internal:8092`（compose 已加 `host-gateway`）；分离部署时还要保证 SFU 与浏览器
能访问 `RECON_SFU__ANNOUNCED_IP` 与 UDP 端口段，必要时启用 TURN。

侧车起来后，把 SFU 的 `sfu.reconstruction.enabled` 改为 `true` 并重启，前端「更多 → 3D 实时重建」
卡片才会出现；`sfu.reconstruction.sidecar-url` 指向本侧车（默认 `http://127.0.0.1:9200`）。

启用真实模型：

```yaml
reconstructor:
  kind: mast3r_slam      # 或 vggt_window
  max_points: 800000
  voxel_size: 0.02
  depth_stride: 1
```

缺权重/依赖时启动会话会返回带安装提示的 `error`，不影响其他会话；`kind: synthetic` 始终可用。

本地开发先跑 `scripts/fetch_third_party.ps1`（Windows）或 `bash scripts/fetch_third_party.sh`（Linux）：
`third_party/` 不入库（VGGT 示例资源约 60 MB、权重约 4.8 GB），仓库里只有下载脚本。

### 2.3 侧车与 SFU 鉴权

- SFU 端 `sfu.auth.secret` 与侧车 `auth.secret` 必须一致。
- 配置 `sfu.reconstruction.token` 为空时，SFU 为每次启动签发短 TTL 的 `RECONSTRUCT` 令牌；
  配置静态令牌则直接使用。
- 前端从不直连侧车；所有操作都走 SFU 信令。

## 3. REST 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/v1/sessions` | 启动会话，返回 `sessionId` / `publisher` / `state` |
| GET | `/v1/sessions/{id}` | 状态：state、points、keyframes、fpsIn/fpsOut、gpuMemMb、latencyMs、skewMs |
| DELETE | `/v1/sessions/{id}` | 停止并删除 WHIP 发布 |
| GET | `/healthz` | 存活与配置摘要（`gpu.available`、`reconstructor`、`source`） |
| GET | `/metrics` | Prometheus 文本指标 |

启动请求示例（多路 + 人工外参）：

```json
{
  "room": "demo",
  "sources": ["peer-a", "peer-b"],
  "mode": "phone",
  "publish": true,
  "auto_pin": true,
  "intrinsics": { "width": 1280, "height": 720, "fx": 980.0, "fy": 980.0, "cx": 640.0, "cy": 360.0 },
  "poses": { "whep:peer-a": { "q": [0, 0, 0, 1], "p": [0, 0, 0] } },
  "extrinsics": { "whep:peer-b": [1, 0, 0, 1.2, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1] }
}
```

- `sources` 省略时退回 `target_peer_id`，为空时表示「房间当前说话者」。
- `extrinsics` 是 16 个行主序浮点数，表示「该源 → 共享世界系」的 4x4；优先级高于 `poses`。
- `poses` 是 ARCore 的 `camera.pose`（`q` 四元数 + `p` 平移），仅在各机共享同一世界系（共享锚点）时可靠。
- `intrinsics` 目前对会话内所有源共用（首版限制）。

## 4. 信令

| 方法 | 参数 | 返回 |
| --- | --- | --- |
| `startReconstruction` | `peerId` 或 `peerIds[]`、`mode`（phone/drone）、`autoPin` | `{sessionId, targetPeerIds, state}` |
| `stopReconstruction` | `sessionId` | `{sessionId, state: "stopped"}` |
| `reconstructionStatus` | `sessionId` | 侧车状态并广播到房间 |
| `setCameraIntrinsics` | `intrinsics{width,height,fx,fy,cx,cy,...}` | 写入发布者 metadata |
| `setReconstructionPose` | `pose{q:[4], p:[3], timestampNs}` | 写入发布者 metadata |

服务端广播 `reconstruction` 事件，字段含 `sessionId`、`state`
（`starting|init|tracking|lost|relocalizing|new_submap|stopped|error`）、`publisher`、
`points`、`fpsIn`、`fpsOut`、`latencyMs`、`gpuMemMb`、`error`。前端据此置顶、展示指标并在停止时
恢复原主画面。

权限：只有房主或带 `admin` 权限的令牌可以启停；侧车自身不会占用房主座位。

## 5. 重建器与跟踪状态机

| kind | 说明 |
| --- | --- |
| `synthetic` | 内置移动点云，仅用于链路验证 |
| `mast3r_slam` | MASt3R-SLAM 流式适配：深度 + 位姿 → 体素去重点云 |
| `vggt_window` | VGGT 滑窗 + 重叠帧 Umeyama 对齐（`window`、`align_min_overlap`、`align_max_residual`） |

两者共用 `TrackingStateMachine`：

- 连续 `lost_after` 次关键帧跟踪失败 → `lost`；
- `relocalize_timeout_s` 内未恢复 → `new_submap`，适配器清空该源地图并上报 `replaced_chunks=[0]`；
- 恢复成功 → `relocalized`，回到 `tracking`。

`replaced_chunks=[0]` 只丢弃该源的分块，其他机位的地图保留（多路融合前提）。

## 6. 多路融合首版

- 每路一个 WHEP 源 + 一个重建器实例，`FusionCoordinator` 按 `recv_time` 排序、`window_s` 统计机位偏差。
- 每路的点云先乘「源 → 共享世界」的 4x4，再合并进渲染地图；`max_points` 对合并结果统一限流。
- 对齐优先级：人工外参 > ARCore pose > 单位阵。
- 单卡默认 `max_sources=1`；2 路建议 24 GB 以上显卡，或改用 `synthetic` / 降低分辨率与关键帧率。

## 7. 验收清单

| 项目 | 状态 | 证据 |
| --- | --- | --- |
| 单路 tick/synthetic：渲染 → WHIP → SFU 视频轨 | 通过 | 房间内出现 `recon-<id>`，960x540 VP8，metadata `kind=reconstruction` |
| 侧车指标（points/keyframes/fpsIn/fpsOut） | 通过 | `/v1/sessions/{id}` 返回递增指标 |
| 停止与生命周期清理 | 通过 | DELETE 会话后 WHIP peer 离开，空房间自动销毁 |
| Java 编译 / 侧车 49 个单测 | 通过 | `mvn compile`、`pytest` |
| 前端构建 | 通过 | `vite build` |
| 前端浏览器点击流程（playwright） | 未执行 | 本机未安装 playwright-cli，仅完成构建与 API 级验证 |
| 真实 MASt3R/VGGT | 未执行 | 本机无 CUDA torch 与权重，见 `docs/feasibility.md` |
| ARCore 位姿/相机共享 | 未执行 | 无 ARCore 真机；代码为可选路径，Camera2 仍为默认 |
| 30 分钟稳定性、2 路曲线 | 待执行 | 按第 8 节在 GPU 机器上跑 |

## 8. 压测方法

```bash
# 1) 连续 30 分钟单路，观察显存是否单调上涨
curl -s -X POST http://127.0.0.1:9200/v1/sessions -H 'content-type: application/json' \
  -d '{"room":"bench","sources":["peer-a"],"publish":true}' | tee /tmp/recon.json

for i in $(seq 1 30); do
  curl -s http://127.0.0.1:9200/v1/sessions/$(jq -r .sessionId /tmp/recon.json) >> /tmp/recon-metrics.log
  sleep 60
done

# 2) 2 路机位：记录 points / fpsIn / fpsOut / gpuMemMb / latencyMs / skewMs 曲线
```

判定：显存不单调上涨（允许 ±100 MB 波动）、端到端延迟稳定在 1–2 s、`dropped` 不持续增长。
OOM 时按「降分辨率 → 降关键帧率 → 缩窗口 → 降点数」的顺序降级（见 `config.yaml`）。

## 9. 排障

| 现象 | 排查 |
| --- | --- |
| 启动会话返回 502/连接失败 | 侧车未启动或 `sfu.reconstruction.sidecar-url` 不对；看 `docker compose logs recon` |
| `publish failed` | SFU 不可达、令牌不匹配、`announced_ip` 不能被 SFU 访问；检查 WHIP DELETE 是否 403 |
| 有 `publisher` 但房间看不到画面 | 3D peer 是否带 `kind=reconstruction`；前端是否过滤了该 metadata |
| 一直 `warming up` / 无点云 | 关键帧被筛掉（`keyframe.min_interval_ms`）或重建器未初始化；查侧车日志 |
| `lost` 后不恢复 | 场景纹理太少或 `relocalize_timeout_s` 太短；可调 `lost_after` 与关键帧率 |
| 多路画面不重合 | 检查 `extrinsics` 的 key 是否为 `whep:<peerId>`，或 pose 是否来自同一共享锚点 |
| 显存持续上涨 | 降低 `max_points` / `render` 分辨率，或减少 `window`；查看 `/metrics` |

## 10. 已知限制

- MASt3R-SLAM / VGGT 的上游 API 按固定版本适配，升级时需要调整 `_UpstreamBackend` / `_VggtBackend`。
- `intrinsics` 目前是会话级单份，不同机型混用会有尺度误差；后续按 `whep:<peerId>` 拆分。
- ARCore 与 Camera2 不能同时占用相机；共享方案需要用 ARCore 独占相机并把纹理转给 WebRTC，
  该路径需要真机验证，当前仅提供 `ArCoreCapture` 探测与 `PoseReporter` 上报。
- 多路融合首版只做时间排序 + 外参/锚点变换，不做跨机位 ICP 精配准。
