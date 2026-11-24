# recon-sidecar

WebRTC 视频流 → 实时 3D 重建 → 以一路普通视频轨发布回房间的 GPU 侧车。

```
发布者 ──WebRTC/WHIP──▶ Java SFU ◀──WHEP 订阅── recon-sidecar
                            ▲                 │ 关键帧筛选 + 重建
                            └──WHIP 发布────────┘ 离屏渲染成视频
```

侧车对外表现为房间里的一个普通发布者（peerId 前缀 `recon-`），所以 Web 与 Android 都能像看普通视频一样看 3D 画面，SFU 媒体链路零改动。

## 环境条件

| 项 | 要求 | 说明 |
|---|---|---|
| Python | **3.10 – 3.12** | `setup_linux.sh` 会校验版本；Windows 脚本固定 3.11 |
| GPU | NVIDIA，显存 **≥ 8 GB** | 单卡默认只跑 1 路真实重建（`reconstructor.max_sources`）；无 GPU 用 `synthetic` |
| 驱动 | 支持 CUDA 12.4（`nvidia-smi` 的 CUDA Version ≥ 12.4，驱动 R550+） | 装的是 cu124 wheel |
| 磁盘 | 源码约 1.2 GB + 权重约 4.8 GB | `third_party/` 不入库，按需 fetch |
| 系统依赖 | Linux：`libgl1`、`libegl1`、`ffmpeg`（`--install-deps` 自动装）；Windows 不需要额外系统包 | 离屏渲染走 OpenGL/EGL；解码用 PyAV 内置 FFmpeg |
| 端口 | HTTP **9200**；出站可达 SFU `8092` 与 UDP 端口段 | WHEP 入流 + WHIP 出流 |
| 必需服务 | `webrtc-sfu-server`（默认 `127.0.0.1:8092`） | 只验证渲染可设 `publish.enabled=false` |

依赖服务与各自安装文档：

| 服务 | 必需 | 文档 |
|---|---|---|
| webrtc-sfu-server（8092） | ✅ | [Java 模块](../webrtc-sfu-module-java/README.md) |
| 浏览器前端（5173） | ⬜ 看画面 | [webrtc-sfu-module-web](../webrtc-sfu-module-web/README.md) |

## 本地运行（不需要 WSL/Docker）

### Windows

```powershell
cd recon-sidecar
powershell -ExecutionPolicy Bypass -File scripts/setup_windows.ps1
powershell -ExecutionPolicy Bypass -File scripts/fetch_third_party.ps1   # 一次性：VGGT 源码 + 权重
powershell -ExecutionPolicy Bypass -File scripts/run_dev.ps1
```

`setup_windows.ps1` 会创建 Python 3.11 虚拟环境、安装 CUDA 版 PyTorch 与侧车依赖，并做一次自检（GPU、opencv、aiortc）。

`scripts/run_dev.ps1` 默认前台运行（输出在终端）；加 `-Background` 则写 `logs\sidecar.log` 与 `logs\sidecar.err`。

### Linux（Ubuntu 24.04+）

```bash
cd recon-sidecar
bash scripts/setup_linux.sh --install-deps   # 首次：sudo 装 python3-venv/ffmpeg/libgl1/libegl1
bash scripts/fetch_third_party.sh            # 一次性：VGGT 源码 + 权重
bash scripts/run_dev.sh
```

`third_party/` 不入库（VGGT 示例资源约 60 MB、权重约 4.8 GB），首次需要跑上面的 fetch 脚本；只想跑合成点云可加 `--skip-weights`，约 1.2 GB 的源码装完即可。

- 默认用系统 `python3`（Ubuntu 24.04 为 3.12）建 `.venv`，装 CUDA 12.4 版 PyTorch；
- 无 GPU 的机器用 `bash scripts/setup_linux.sh --cpu`，只要合成点云则加 `--skip-torch`；
- 编辑期热重载 `bash scripts/run_dev.sh --reload`，换端口 `--port 9300`；
- 后台运行 `bash scripts/run_dev.sh --background`，日志写 `logs/sidecar.log` 与 `logs/sidecar.err`；
- `logs/`、`third_party/`、`output/` 都在 `.gitignore` 里，运行产物和权重不会进提交；
- 脚本是 LF 换行，若从 Windows 拷到 Linux 提示 `bad interpreter`，先 `sed -i 's/\r$//' scripts/*.sh` 或直接用 `bash scripts/xxx.sh`。

## GPU 部署（Docker）

```bash
cp .env.example .env              # 填 RECON_AUTH_SECRET / RECON_SFU_BASE_URL / RECON_ANNOUNCED_IP
mkdir -p models data              # 权重挂到 ./models
docker compose up -d --build      # 需要 NVIDIA Container Toolkit
curl http://127.0.0.1:9200/healthz
```

架构、接口、验收清单与排障见 [`../docs/RECON-3D.md`](../docs/RECON-3D.md)。
长稳/延迟压测：`python scripts/bench_recon.py --room bench --sources peer-a --minutes 30 --out soak.csv`。

## 快速验证

1. 启动 SFU（8092），浏览器进房并开摄像头。
2. 启动侧车，用录制视频跑通合成点云链路：

```powershell
$env:RECON_SOURCE__KIND = "file"
$env:RECON_SOURCE__FILE = "D:\samples\room.mp4"
$env:RECON_PUBLISH__ENABLED = "false"   # 只渲染，不发布
python -m recon.main
```

```bash
# Linux 等价写法
RECON_SOURCE__KIND=file RECON_SOURCE__FILE=/data/room.mp4 RECON_PUBLISH__ENABLED=false \
  bash scripts/run_dev.sh
```

3. 无视频源时用 `synthetic` 重建器自带的运动点云验证渲染与发布：

```powershell
python -m recon.main
# 另一个终端
curl -X POST http://127.0.0.1:9200/v1/sessions `
  -H "Content-Type: application/json" `
  -d '{\"room\":\"test2\",\"target_peer_id\":\"\",\"mode\":\"phone\"}'
```

侧车会以 `recon-<sessionId>` 发布一路 960×540@12fps 视频，前端把它当普通 tile 显示。

## 启动后验证

```bash
curl http://127.0.0.1:9200/healthz     # 进程与 GPU
curl http://127.0.0.1:9200/metrics     # 帧率、队列、丢帧、点数、显存
```

`healthz` 返回 200 只说明进程与渲染器就绪；真实模型能否用，还要看创建会话后返回的 `error` 字段——缺权重时是带安装提示的错误，不影响其他会话。

前端要出现「更多 → 3D 实时重建」入口，SFU 侧还得打开开关：`sfu.reconstruction.enabled=true`，`sfu.reconstruction.sidecar-url` 指向本服务（默认 `http://127.0.0.1:9200`），改完**重启 SFU**。

## REST

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/healthz` | 进程与 GPU 状态 |
| GET | `/metrics` | 输入/处理/发布帧率、队列、丢帧、点数、显存 |
| POST | `/v1/sessions` | `{room, target_peer_id, mode, sources[], intrinsics?, publish?}` |
| GET | `/v1/sessions/{id}` | 跟踪状态、帧率、点数、显存、延迟 |
| DELETE | `/v1/sessions/{id}` | 停止并清理 |

`auth.secret` 非空时，REST 需要 `Authorization: Bearer <token>`，令牌由 SFU 的 `TokenService` 以同一密钥签发，claims 里需含 `perm: ["reconstruct"]` 或 `scope: "reconstruct"`。

## 启用真实模型

```yaml
# config.yaml
reconstructor:
  kind: mast3r_slam      # 或 vggt_window
  max_points: 800000
  voxel_size: 0.02
  depth_stride: 1
  lost_after: 3            # 连续 3 个关键帧跟丢才进入 lost
  relocalize_timeout_s: 3  # 3 秒内未重定位则新建子图
```

- `mast3r_slam`：安装 MASt3R-SLAM（含权重）后可用；缺依赖时启动会话会返回带安装指引的 `error`，不影响其他会话。

两个真实重建器的获取方式不同，别混：

| kind | 需要什么 | 怎么装 |
|---|---|---|
| `vggt_window` | VGGT 源码 + 权重（约 4.8 GB） | 本仓库脚本：`scripts/fetch_third_party.ps1` / `.sh` |
| `mast3r_slam` | 上游 `mast3r_slam` 包 + MASt3R 权重 | 按 [naver/mast3r](https://github.com/naver/mast3r) 自行安装，`python -c "import mast3r_slam.slam"` 能通过即可 |

`mast3r_slam` 是用 `importlib.import_module("mast3r_slam.slam")` 加载的独立包，**不在 `third_party/`**，fetch 脚本不会拉它。
- `vggt_window`：滑窗推理 + 重叠帧 Umeyama 对齐；`window` 控制每次推理的帧数，`align_min_overlap`/`align_max_residual` 控制对齐可信度。
- 两者共用同一跟踪状态机（`tracking` / `lost` / `relocalizing` / `new_submap`）；新建子图时通过 `replaced_chunks=[0]` 让渲染端丢弃旧点云。
- 无 GPU 时保持 `kind: synthetic`，整条「取流 → 重建 → 渲染 → 回推」链路仍可验证。

## 目录

```
src/recon/
  ingest/       WHEP 订阅、视频文件回放、帧队列
  pipeline/     关键帧筛选、会话编排、状态机、多路融合
  reconstruct/  重建器接口、合成点云、MASt3R-SLAM/VGGT 适配器、跟踪状态机、几何工具、离线落盘
  render/       纯 numpy 点光栅化（可选 moderngl 加速）
  publish/      自定义 VideoStreamTrack 与 WHIP 发布
  output/       点云增量协议、指标
```

## 已知边界

- 单卡 8 GB 默认只跑 1 路真实重建；`reconstructor.max_sources` 控制上限。
- WHEP 只支持完整 SDP 交换，侧车在 `setLocalDescription` 后等待 ICE 收集完成再 POST。
- 真实模型需要 CUDA torch 与权重（本机未安装，见 `docs/feasibility.md`）；适配器把上游 API 隔离在 `_UpstreamBackend` / `_VggtBackend`，按所固定的上游版本调整即可。
- 多路融合需要共享锚点或外参标定，当前版本按 `recv_time` 顺序喂给同一重建器，融合质量在后续阶段提升。
