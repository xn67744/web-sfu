# 实时语音翻译（GPU sidecar）

给 SFU 用的中英翻译进程。架构、信令对接和部署步骤见 [docs/TRANSLATION.md](../../docs/TRANSLATION.md)。这里只保留本目录怎么启动。

浏览器里对某个成员选择对方的语言之后，SFU 把这个人的麦克风解成 PCM 送到这里，再把合成语音编成一条私有音轨送回该收听者。其他人仍听原声。

```
PCM ─► 80Hz 高通 ─► Silero-VAD ─► 分段 ─► 降噪 + AGC ─► SenseVoice ─► Qwen2.5 ─► CosyVoice
                                      字幕先出 ◄──────────────┘            │
                                      语音随后 ◄───────────────────────────┘
```

分段、识别、翻译、配音在四个队列里各自跑，配音慢了只会丢语音，不会拖住字幕。

## 环境条件

| 项 | 要求 | 说明 |
|---|---|---|
| Python | **3.10+**（建议 3.11 / 3.12） | 依赖见 `requirements.txt` / `requirements-gpu.txt` |
| GPU | NVIDIA，显存 **≥ 8 GB** | 三个模型常驻约 6–7 GB；只有 6 GB 时设 `SPEECH_MT=marian` |
| 驱动 | 支持 CUDA 12.8（`nvidia-smi` 的 CUDA Version ≥ 12.8，驱动 R570+） | 装的是 cu128 wheel |
| 磁盘 | 约 **7 GB** | Opus-MT 1.2 GB + SenseVoice 1 GB + Qwen 3 GB + CosyVoice 2 GB |
| 端口 | `9108`（WebSocket） | 只给 SFU 连，不要暴露到公网 |
| 系统依赖 | 无必须项（PCM 由 SFU 直接送入）；`ffmpeg` 仅在处理音频文件时需要 | — |
| 必需服务 | `webrtc-sfu-server`，且 `sfu.translation.sidecar-url` 指向本服务 | 默认 `ws://127.0.0.1:9108/v1/stream` |

完整部署步骤（含 SFU 侧配置与排障）见 [docs/TRANSLATION.md](../../docs/TRANSLATION.md)。

## 变量

| 变量 | 默认 | 含义 |
|---|---|---|
| `SPEECH_ENGINE` | `auto` | `gpu` / `auto` 用 CUDA（没有 CUDA 时用 CPU 跑真模型）；`mock` 只出提示音 |
| `SPEECH_VAD` | `auto` | `silero`（推荐）/ `energy`（纯能量阈值） |
| `SPEECH_DENOISE` | `auto` | `auto` 用 noisereduce，没装则用内置谱减；`off` 关闭 |
| `SPEECH_AGC` | `1` | 整段自动增益到 −20 dBFS，远场说话也能听清 |
| `SPEECH_MT` | `auto` | `qwen`（Qwen2.5-1.5B，带上一句上下文）/ `marian`（Opus-MT，快但生硬） |
| `SPEECH_TTS` | `auto` | `cosyvoice`（中英共用）/ `mms`（仅英文，音质一般） |
| `SPEECH_HANG_MS` | `700` | 静音多久算一句话结束。调小更容易切碎，调大延迟更高 |
| `SPEECH_SOFT_MS` / `SPEECH_SOFT_HANG_MS` | `6000` / `320` | 已经说了 6 秒后，320 ms 停顿就可以断句，长句不用等满 15 秒 |
| `SPEECH_MAX_MS` | `15000` | 硬上限，超了就在词中间切断并保留 200 ms 重叠给下一句 |
| `SPEECH_PREROLL_MS` | `600` | 判定说话之前先留住的音频，防止吞掉开头几个字 |
| `SPEECH_HOST` / `SPEECH_PORT` | `127.0.0.1` / `9108` | 与 `sfu.translation.sidecar-url` 一致 |

## GPU

需要 NVIDIA 驱动和 CUDA 版 PyTorch。权重放在 `models/`（不进 git）：

| 用途 | 模型 | 许可 | 显存 |
|---|---|---|---|
| 端点检测 | Silero-VAD（pip 包自带 onnx） | MIT | CPU |
| 听写 | SenseVoice-Small（ModelScope） | Apache-2.0 | ~1 GB |
| 翻译 | Qwen2.5-1.5B-Instruct（默认） | Apache-2.0 | ~3 GB |
| 翻译（降级） | Opus-MT zh-en / en-zh | CC-BY-4.0 | ~1.2 GB |
| 配音 | CosyVoice-300M-SFT（中英） | Apache-2.0 | ~2 GB |

```bash
cd tools/speech-translate
python -m pip install torch==2.11.0+cu128 --index-url https://download.pytorch.org/whl/cu128
python -m pip install -r requirements-gpu.txt
python server.py
```

权重按平台选一个下载脚本（缺哪个补哪个，可重复执行）：

```bash
# Windows
powershell -File download-models.ps1

# Ubuntu / macOS（需要 curl；用 bash 调用就不依赖可执行位）
bash download-models.sh
```

`download-models.sh` 与 `.ps1` 的模型清单一致；在 Ubuntu 上用 `pwsh -File download-models.ps1` 也可以，脚本会自动区分 `curl` 与 `curl.exe`。

`server.py` 本身没有 Windows 专属代码（模型路径相对脚本目录解析），Linux 上装好驱动和依赖即可直接运行。

PyPI 上的 `torch` 是 CPU 版，装上之后日志会是 `CUDA is not available`，翻译会变成一声提示音。RTX 显卡必须用上面的 cu128 安装命令。

显存大约 6–7 GB（SenseVoice + Qwen2.5-1.5B + CosyVoice）。8 GB 的卡够用；只有 6 GB 时设 `SPEECH_MT=marian` 换成 Opus-MT。

`download-models.ps1` / `.sh` 会先拉 Qwen2.5-1.5B。它失败也不影响启动：`SPEECH_MT=auto` 会自动退回已经下载好的 Opus-MT。

延迟参考（RTX 4070 Laptop，单路）：一句话结束到字幕约 0.6–1.2 秒，语音再晚 0.5–1.5 秒；连续长句按软断句 6 秒左右开始出。

**CosyVoice-300M-SFT 两个下载脚本都不包含**，需要手工补一次，否则中文配音只有字幕（英文会退到 MMS）：

```bash
python -c "from modelscope.hub.snapshot_download import snapshot_download; \
snapshot_download('iic/CosyVoice-300M-SFT', local_dir='models/cosyvoice-300m-sft')"
```

`server.py` 会校验 `models/cosyvoice-300m-sft/llm.pt` ≥ 500 MB，不合格时只出字幕、不报错退出。

## 第三方源码（CosyVoice / Matcha-TTS）

`third_party/` 同样不入库（根 `.gitignore` 已忽略），首次需要放一次。目录名不能改——`server.py` 按固定路径注入 `sys.path`：

```bash
cd tools/speech-translate
mkdir -p third_party && cd third_party
git clone --depth 1 https://github.com/FunAudioLLM/CosyVoice.git CosyVoice-main
git clone --depth 1 https://github.com/shivammehta25/Matcha-TTS.git Matcha-TTS-main
```

CosyVoice 的 Python 依赖比本目录的 `requirements-gpu.txt` 多（`conformer`、`HyperPyYAML`、`librosa`、`wetext`、`x-transformers` 等，完整清单见 `CosyVoice-main/requirements.txt`）。缺哪个会在日志里以 `ModuleNotFoundError` 指出，装上后重启即可；装不上时只是配音退化为“只有字幕”，识别与翻译不受影响。

## 启动与验证

```bash
python server.py          # 监听 ws://127.0.0.1:9108/v1/stream
```

就绪日志应包含：

```text
translation will use NVIDIA GeForce ... GPU
VAD: silero
translator ready: Qwen2.5-1.5B-Instruct
warmup asr ok / mt ok / tts ok
listening on ws://127.0.0.1:9108/v1/stream engine=cuda
```

`engine=mock` 是提示音模式；出现 `CUDA is not available` 说明装成了 CPU 版 torch。

## 依赖缺失时的行为

| 缺什么 | 结果 |
|---|---|
| `silero-vad` | 退回自适应能量 VAD（噪声环境下容易误判） |
| `noisereduce` | 用内置谱减（轻一些，但不会完全没有） |
| `scipy` | 用纯 Python 的 biquad 循环，慢一点，结果一样 |
| Qwen2.5 权重 | 退回 Opus-MT |
| `cosyvoice-300m-sft` | 英文退回 MMS；中文只有字幕没有声音 |

## 只检查 SFU 是否接通

```bash
pip install -r requirements.txt
SPEECH_ENGINE=mock python server.py      # Windows: set SPEECH_ENGINE=mock 后换行再 python server.py
```

选中语言后会听到一声提示音，字幕是固定的 “hello / 你好”，不是真正的翻译。
