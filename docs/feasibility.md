# 实时 3D 重建可行性（阶段 2 结论）

> 机器可读数据：`docs/feasibility.json`（同一脚本可复跑）
> 复现命令：
> ```powershell
> cd recon-sidecar
> ./.venv/Scripts/python.exe scripts/feasibility.py --out ../docs/feasibility.json
> ```

## 1. 环境

| 项 | 值 |
| --- | --- |
| OS / Python | Windows 10 (19045) / Python 3.11.5 |
| CPU | 32 逻辑核（i9-13900HX） |
| GPU | RTX 4070 Laptop 8 GB（驱动 572.83），**本次未安装 CUDA torch** |
| 输入 | 脚本生成的 10 s / 24 fps / 960×540 合成环绕视频（无样片、无 ffmpeg 依赖） |
| 软件 | 无 COLMAP、无 ffmpeg；侧车依赖（numpy/opencv/aiortc/av/fastapi）已装 |

## 2. 实测结果

| 环节 | 指标 | 结论 |
| --- | --- | --- |
| 落帧（JPEG 92，按 8 fps 抽样） | 80 帧 / 0.59 s ≈ **136 fps** | I/O 与解码不是瓶颈，1 路 8 fps 只占约 6% |
| 关键帧门控（模糊 + 变化像素比例 + 最大间隔） | 240 帧 / 0.79 s ≈ **305 fps，3.28 ms/帧** | 可 30 路并发做门控仍有余量 |
| 点云渲染 10 万点 @960×540 | **48 fps（20.7 ms/帧）** | 12 fps 目标下余量充足 |
| 点云渲染 30 万点 @960×540 | **16.7 fps（59.8 ms/帧）** | 仍可跑 12 fps，但已接近上限 |
| 关键帧产出率 | 每 1 s 1 帧（max_gap 生效），10 s 视频 10 个关键帧 | 与「2–5 fps 上限 + 静止兜底」的预算一致 |

说明：合成视频运动量偏小（慢速平移），因此 `min_motion` 从「平均灰度差 6」改为「变化像素占比 1.5%」，避免慢平移被误判为静止；真实手机/无人机场景通常远高于该阈值，建议在阶段 3 用真实录屏复标一次。

## 3. 结论

1. **CPU 侧的摄取、关键帧筛选、离屏渲染在 8 GB 显存的目标分辨率（512–640 长边、12 fps、≤30 万点）下可行**，无需 GPU 即可跑通「视频 → 点云 → 视频」的骨架。
2. **真正的风险在重建模型**：本机未安装 CUDA torch、无 MASt3R/VGGT 权重、无 COLMAP，因此「单帧 300–800 ms、8 GB 能否容纳 MASt3R-SLAM」尚未被实测。这是下一阶段的准入门槛，不能靠估算跳过。
3. 渲染点云从 10 万增到 30 万，帧耗时从 20.7 ms 增到 59.8 ms（近线性）。**点数上限应作为第一降级项**（配置已有 `reconstructor.max_points`）。

## 4. 真实模型验证清单（在 GPU 机器上执行）

```powershell
# 1) CUDA torch（本机之前用 -SkipTorch 跳过了）
cd recon-sidecar
./.venv/Scripts/python.exe -m pip install torch --index-url https://download.pytorch.org/whl/cu124
./.venv/Scripts/python.exe -c "import torch;print(torch.cuda.is_available(), torch.cuda.get_device_name(0))"

# 2) 采一段真实手机视频（或从房间录制），落帧
./.venv/Scripts/python.exe scripts/dump_frames.py --video D:\samples\room.mp4 --out runs\room

# 3) 质量基线：COLMAP（可选，需要单独安装）
colmap feature_extractor --database_path runs\room\colmap.db --image_path runs\room\keyframes
colmap mapper --database_path runs\room\colmap.db --image_path runs\room\keyframes --output_path runs\room\sparse

# 4) MASt3R-SLAM / VGGT
#    按各自 README 放置权重，然后把 config.yaml 的 reconstructor.kind 改成 mast3r_slam / vggt_window
```

**准入标准（不满足则不进入在线阶段）**：

- 单关键帧（长边 640）端到端耗时 ≤ 1 s；
- 连续 10 分钟显存不单调上涨（允许锯齿，不出现只增不减）；
- 同一段 10 s 视频，重建点云与 COLMAP 基线的相机轨迹相对误差 ≤ 5%（或主观上无明显漂移/穿模）；
- 跟丢后能在 3 s 内重定位并新建子图，不崩溃。

## 5. 8 GB 显存降级顺序

1. 输入长边 640 → 512；
2. 关键帧上限 8 fps → 4 fps；
3. 重建窗口（关键帧数量）减半；
4. `max_points` 30 万 → 15 万；
5. 仍 OOM：该会话标记 `error`，保留已有点云渲染，不再接收新关键帧。

## 6. 已排除的假设

- **WSL2 方案**：本机未安装 WSL2，改为 Windows 原生 venv；容器化放到 GPU 服务器阶段。
- **浏览器直连侧车渲染**：改为侧车离屏渲染 + WHIP 回推，Web/Android 零改造观看。
- **多路简单并列**：ARCore 世界系每机独立、RTP 时间戳跨发布者不可比，必须先做时间对齐与坐标统一（见 `docs/RECON-3D.md` 规划）。
