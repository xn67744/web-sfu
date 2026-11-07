# 实时语音翻译（GPU sidecar）

给 SFU 用的中英翻译进程。架构、信令对接和部署步骤见 [docs/TRANSLATION.md](../../docs/TRANSLATION.md)。这里只保留本目录怎么启动。

浏览器里对某个成员选择对方的语言之后，SFU 把这个人的麦克风解成 PCM 送到这里，再把合成语音编成一条私有音轨送回该收听者。其他人仍听原声。

| 变量 | 默认 | 含义 |
|---|---|---|
| `SPEECH_ENGINE` | `auto` | `gpu` / `auto` 用 CUDA（没有 CUDA 时用 CPU 跑真模型）；`mock` 只出提示音 |
| `SPEECH_ASR` | SenseVoice-Small | 中文听写。权重在 `models/sensevoice-small` |
| `SPEECH_HOST` / `SPEECH_PORT` | `127.0.0.1` / `9108` | 与 `sfu.translation.sidecar-url` 一致 |

## GPU

需要 NVIDIA 驱动和 CUDA 版 PyTorch。权重放在 `models/`（不进 git）。听写用阿里 FunASR 的 SenseVoice-Small（ModelScope），翻译用 Opus-MT 中译英，英文配音用 MMS。Hugging Face 大文件用 `download-models.ps1` 下载。

```bash
cd tools/speech-translate
python -m pip install torch==2.11.0+cu128 --index-url https://download.pytorch.org/whl/cu128
python -m pip install -r requirements-gpu.txt
python server.py
```

PyPI 上的 `torch` 是 CPU 版，装上之后日志会是 `CUDA is not available`，翻译会变成一声提示音。RTX 显卡必须用上面的 cu128 安装命令。

一路翻译在 GPU 上大约 0.8–1.5 秒可听到一句译文。显存大约 6 GB 起；同时开多路会排队用同一块 GPU。

## 只检查 SFU 是否接通

```bash
pip install -r requirements.txt
set SPEECH_ENGINE=mock
python server.py
```

选中语言后会听到一声提示音，字幕是固定的 “hello / 你好”，不是真正的翻译。
