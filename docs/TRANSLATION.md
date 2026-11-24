# 实时语音翻译

收听者指定某一个远端成员正在说的语言（`zh` 或 `en`）。SFU 继续把原声转发给其他人；只给这个收听者多送一条译文音轨，并在他的页面上关掉那一个人的原声。没被选中的人仍听原声。

延迟是「说完一句、停一下」之后：字幕约 0.6–1.2 秒，语音再晚 0.5–1.5 秒。不对齐口型，字幕刻意先于语音到达。

## 1. 架构

浏览器不跑模型。模型在 SFU 本机的一个 Python 进程里，SFU 用本机 WebSocket 把 PCM 送进去。

```text
说话人浏览器                SFU (Java)                         翻译进程 (Python :9108)
麦克风 Opus ──────────►  解码麦克风 PCM
                         │  原声编码帧继续转发给其他收听者
                         │
收听者 setTranslation ─►  只给这个收听者挂 AudioTrackSink
                         │  4 阶低通 + 重采样 16 kHz mono，约 200 ms 一包
                         ├─────────────────────────────────►  80Hz 高通 ─► Silero-VAD ─► 分段
                         │                                    ─► 降噪 + AGC ─► SenseVoice
                         │                                    ─► Qwen2.5 翻译 ──► 字幕（先发）
                         │                                    ─► CosyVoice 合成（随后）
                         ◄─────────────────────────────────  16 kHz PCM + 字幕
                         线性插值升到 48 kHz，10 ms 一帧
                         订阅连接上新增 source=translation 的 Opus 轨
收听者浏览器 ◄──────────  只播放这一条译文，该成员原声本地静音
```

三个进程的职责：

| 进程 | 代码 | 做什么 |
|---|---|---|
| 会议页 / SDK | `webrtc-sfu-module-web`，Android `SfuClient.setTranslation` | 发起翻译、播放选中的那一路声音、显示字幕 |
| SFU | `com.mti.webrtc.sfu.translate` | 从发布者麦克风取 PCM（先抗混叠重采样），维持每人每路一条私有译文轨 |
| sidecar | `tools/speech-translate/server.py` | 端点检测、降噪、听写、翻译、合成。四个阶段各自排队，同一块 GPU 上的前向串行 |

一路翻译对应 sidecar 上的一条 WebSocket：`收听者 peerId + 被翻译的发布者 peerId`。发布者离开或收听者选回「原声」时，这条连接和译文轨一起关掉。发布者还没开麦时，请求会先挂起，等麦克风轨出现再接上。

### 1.1 模型

权重在 `tools/speech-translate/models/`，不进 git。目录里已经有对应文件时不再访问网络。

| 环节 | 目录 | 模型 | 许可 | 脚本会下载 |
|---|---|---|---|---|
| 端点检测 | pip `silero-vad` | **Silero-VAD v5**（onnx，CPU 实时） | MIT | pip |
| 降噪 | pip `noisereduce` | 整段维纳降噪；没装则用内置谱减 | MIT | pip |
| 听写 | `models/sensevoice-small` | 阿里 FunASR **SenseVoice-Small**（ModelScope `iic/SenseVoiceSmall`），`language=auto` | Apache-2.0 | 是 |
| 翻译 | `models/qwen2.5-1.5b-instruct` | **Qwen2.5-1.5B-Instruct**，带上一句上下文 | Apache-2.0 | 是 |
| 翻译（降级） | `models/opus-mt-{zh-en,en-zh}` | Helsinki-NLP Opus-MT | CC-BY-4.0 | 是 |
| 配音（中英） | `models/cosyvoice-300m-sft` | **CosyVoice-300M-SFT**，中文「中文女」、英文「英文女」 | Apache-2.0 | 是 |
| 配音（降级） | `models/mms-tts-eng` | Meta `facebook/mms-tts-eng`，仅英文 | CC-BY-NC | 是 |

两个方向都开箱可用。Qwen2.5 不在时自动退回 Opus-MT（`SPEECH_MT=marian` 可强制）；CosyVoice 不在时英文退回 MMS，中文只出字幕不出声。

### 1.2 分段与降噪

一句结束的判定改成两级，单阈值做不到「不切碎」又「不拖延」：

- 静音 **700 ms** 一定断句（换气不再切成两段）；
- 已经说了 **6 秒**后，**320 ms** 停顿就可以断（长句不用等到 15 秒）；
- **15 秒**是硬上限，超了在词中间切断，保留 200 ms 重叠，下一句识别后按最长公共前缀去掉重复的字。

起音前留 600 ms 前置音频，句尾留 200 ms，避免吞掉开头和结尾的字。静音不会送进 SenseVoice。识别结果若只是「嗯 / 啊」这类填充，直接丢掉，不翻译、不配音。

降噪和 AGC 放在**整句出来之后**做，不在流式音频上做：整段处理效果更好，而且不额外增加延迟。只有 80 Hz 高通是逐帧流式的，用来去掉低频轰鸣和桌面撞击。

### 1.3 页面上听哪一路

选择按**远端成员**生效，互不影响。

| 成员列表里的选项 | 这个人的原声 | 这个人的译文 |
|---|---|---|
| 原声（默认） | 画面元素播放 | 不播放 |
| 对方说中文，听英文 | 关掉 | `RemoteAudioBus` 播放 |
| 对方说英文，听中文 | 关掉 | 同上 |

原声仍在媒体流里，只是本页不放。其他参会者不受影响。选回「原声」会 `setTranslation { sourceLang: off }`，拆掉译文轨并恢复原声。

## 2. 对接

加入房间的响应里看 `features`：

```json
{ "translation": true, "translationLanguages": ["zh", "en"] }
```

`translation: false` 时不要展示语言选择。SFU 配置 `sfu.translation.enabled=false` 会得到这个结果。

### 2.1 信令

WebSocket `/ws`，与协议 v2 的其他请求一样：`{"id","method","data"}`。

请求：

```json
{ "id": 7, "method": "setTranslation", "data": { "peerId": "xn3", "sourceLang": "zh", "targetLang": "en" } }
```

| 字段 | 含义 |
|---|---|
| `peerId` | 要翻译的**远端发布者**，不是自己 |
| `sourceLang` | 对方正在说的语言：`zh`、`en`，或 `off` 取消 |
| `targetLang` | 可省略。省略时取另一种语言。不能和 `sourceLang` 相同 |

成功时 `data.enabled` 为 true，并带 `peerId`、`sourceLang`、`targetLang`、`live`。sidecar 没启动时失败码是 `TRANSLATION`，消息里会有 sidecar 地址。

服务端随后可能重新发订阅 `offer`（多了一条音频）。客户端按原有 `answer` 流程处理。轨道描述：

| 字段 | 值 |
|---|---|
| `kind` | `audio` |
| `source` | `translation` |
| `streamId` | `{发布者 peerId}-translation` |
| 编码 | Opus |

字幕是不带 `id` 的通知，一句一条：

```json
{
  "method": "translation",
  "data": {
    "peerId": "xn3",
    "sourceLang": "zh",
    "targetLang": "en",
    "sourceText": "你好",
    "text": "Hello."
  }
}
```

`peerId` 仍是被翻译的那个人。

### 2.2 Web

产品页已经接好：成员列表下拉框调用 `setTranslation`。自己的页面要接时：

```javascript
await client.setTranslation(remotePeerId, 'zh', 'en')  // 对方说中文，听英文
await client.setTranslation(remotePeerId, 'off')       // 恢复原声
```

SDK 在 `webrtc-sfu-module-web/src/sdk/sfu-client.js`。播放策略在 `useSession.js` 的 `remoteAudioSources()` 和 `VideoTile.vue`：`source === 'translation'` 的轨不要放进视频格子；选中翻译时把该 `peerId` 的麦克风轨 `enabled = false`。

### 2.3 Android

SDK 方法：

```kotlin
client.setTranslation(remotePeerId, "zh", "en") { result -> }
client.setTranslation(remotePeerId, "off") { }
```

示例界面（`RoomActivity`）已经接好，和 Web 端一致：

| 位置 | 行为 |
|---|---|
| 成员列表每一行 | 名字下面出现翻译下拉：原声 / 对方说中文，听英文 / 对方说英文，听中文 |
| 选中某种语言 | 调 `setTranslation(peerId, sourceLang, targetLang)`，关掉这个人的原声 |
| 选回「原声」 | 调 `setTranslation(peerId, "off")`，恢复原声 |
| 字幕 | 收 `translation` 通知，在该成员行下面显示译文 |
| 影院模式 | 进影院前把所有翻译关掉，影院内不显示下拉 |
| `features.translation=false` | 不显示下拉 |

自己接界面时注意两点：`source == "translation"` 的远端音频轨只在自己选中了那个人的译文时播放，其余时间把它的音量压到 0；同时把该发布者原来的麦克风轨静音，否则原声和译文会叠在一起。Android 的远端音频由 `JavaAudioDeviceModule` 自动混音，用 `AudioTrack.setVolume(0.0)` 而不是 `setEnabled(false)` 才能可靠静音。

### 2.4 换掉翻译进程

SFU 只认下面这个 WebSocket，不关心里面是哪个模型。自建引擎时保持帧格式即可。

地址默认 `ws://127.0.0.1:9108/v1/stream`。每个连接：

1. 服务端连接后，sidecar 先发文本 `{"type":"ready","engine":"cuda"}`。
2. SFU 发文本 `{"type":"start","source":"zh","target":"en","rate":16000}`。
3. 之后是二进制：16 kHz、单声道、s16le PCM，大约每 400 ms 一块。
4. sidecar 在一句结束时先发文本 `{"type":"caption","sourceText":"你好","text":"Hello."}`，再发二进制 16 kHz s16le PCM（合成语音）。没有人声就不要回音频。

`source` / `target` 只有 `zh` 和 `en`。SFU 把返回的 PCM 重复采样成 48 kHz 再推进 Opus。

## 3. 部署

sidecar 必须能被 **SFU 进程**连到。浏览器不连 9108。默认只绑 `127.0.0.1`，不要把这个端口暴露到公网。SFU 和 sidecar 不在同一台机器时，改两边的地址，并用防火墙限制来源。

建议启动顺序：先 sidecar，再 SFU，再打开会议页。sidecar 晚启动时，用户选择翻译会收到「翻译服务未启动」。

### 3.1 机器

- NVIDIA 驱动。本仓库在 RTX 4070 Laptop、驱动 572 上用 CUDA 12.8 的 PyTorch 验证过。
- 显存 6–7 GB。SenseVoice（约 1 GB）、Qwen2.5-1.5B（约 3 GB）、CosyVoice-300M（约 2 GB）同时驻留；只有 6 GB 时设 `SPEECH_MT=marian` 换 Opus-MT。多路翻译共用一把锁，排队而不是各占一份模型。
- Python 3.11–3.14 均可尝试；当前环境是 3.14。SFU 本身仍用 JDK 21 运行。
- 系统要有 `curl`（下载 Helsinki / MMS 权重）。听写权重走 ModelScope。

### 3.2 安装 sidecar

在 `tools/speech-translate`：

```bash
python -m pip install torch==2.11.0+cu128 --index-url https://download.pytorch.org/whl/cu128
python -m pip install -r requirements-gpu.txt
```

PyPI 上不带 `+cu128` 的 `torch` 是 CPU 包。装成 CPU 包时日志是 `translation will use CPU`，能翻译但明显更慢。确认：

```bash
python -c "import torch; print(torch.__version__, torch.cuda.is_available())"
```

应看到 `2.11.0+cu128 True`。

下载权重（Windows 与 Ubuntu 各有一个脚本，模型清单一致；Hugging Face 的 Python 客户端在这台机器上会卡住大文件，脚本改用 curl 镜像和 ModelScope）：

```powershell
cd tools/speech-translate
powershell -File download-models.ps1
python server.py
```

```bash
# Ubuntu / macOS
cd tools/speech-translate
bash download-models.sh
python server.py
```

就绪日志：

```text
translation will use NVIDIA GeForce RTX 4070 Laptop GPU
VAD: silero
loading translator models/qwen2.5-1.5b-instruct
translator ready: Qwen2.5-1.5B-Instruct
warmup asr ok / mt ok / tts ok
listening on ws://127.0.0.1:9108/v1/stream engine=cuda
```

`engine=mock` 表示没有在跑真模型。`SPEECH_WARMUP=1`（默认）会在后台把三个模型都载入，第一句不用再等 20 秒。看不到 `VAD: silero` 说明 `silero-vad` 没装好，会退回能量阈值。

只想确认 SFU 和页面是否接通、暂时不下载模型：

```bash
pip install -r requirements.txt
SPEECH_ENGINE=mock python server.py      # Windows: set SPEECH_ENGINE=mock 后换行再 python server.py
```

此时选中语言后只有一声提示音，字幕固定是 hello / 你好。

### 3.3 SFU

`webrtc-sfu-server/src/main/resources/application.yml`：

```yaml
sfu:
  translation:
    enabled: true
    sidecar-url: ws://127.0.0.1:9108/v1/stream
    chunk-ms: 200
```

`chunk-ms` 是每一包的上限延迟，400 改成 200 就少等 200 ms。再小收益有限，WebSocket 消息数会翻倍。

| 项 | 默认 | 含义 |
|---|---|---|
| `enabled` | `true` | 关闭后 `features.translation` 为 false，调用返回 TRANSLATION |
| `sidecar-url` | `ws://127.0.0.1:9108/v1/stream` | 必须和 sidecar 的 `SPEECH_HOST` / `SPEECH_PORT` 一致 |
| `chunk-ms` | `400` | 送给 sidecar 的 PCM 包长，最小按 200 ms 处理 |

改端口时同时设环境变量，例如 `SPEECH_PORT=9108`。不要只改一边。

SFU 用 JDK 21 启动（与现在的服务端构建一致）。翻译不需要额外的 Maven profile。

### 3.4 会议页

```bash
cd webrtc-sfu-module-web
npm install
npm run dev
```

打开 `http://localhost:5173/?room=demo`。两人进同一房间并开麦。成员列表里对**对方**选择语言。名字下会出现「只播放译文」和识别出的英文字幕。

生产站点用 `npm run build` 或 `npm run build:sfu` 发布前端。只升级了 Java、浏览器仍是旧页面时，原声和译文会叠在一起，或选了翻译仍听到原声。

### 3.5 环境变量（sidecar）

| 变量 | 默认 | 含义 |
|---|---|---|
| `SPEECH_ENGINE` | `auto` | `auto` / `gpu`：有 CUDA 用 GPU，否则 CPU 真模型。`cpu` 强制 CPU。`mock` 提示音 |
| `SPEECH_HOST` | `127.0.0.1` | 监听地址 |
| `SPEECH_PORT` | `9108` | 监听端口 |
| `SPEECH_COMPUTE` | GPU `float16`，CPU `int8` | 仅影响预留的推理选项；SenseVoice 本身走 FunASR |
| `SPEECH_VAD` | `auto` | `silero` / `energy`。没装 silero-vad 时自动退回能量阈值 |
| `SPEECH_DENOISE` | `auto` | `auto`（noisereduce，没有则内置谱减）/ `off` |
| `SPEECH_AGC` | `1` | 整段增益到 `SPEECH_AGC_TARGET`（默认 −20 dBFS） |
| `SPEECH_MT` | `auto` | `qwen` / `marian` |
| `SPEECH_TTS` | `auto` | `cosyvoice` / `mms` |
| `SPEECH_HANG_MS` | `700` | 静音多久断句 |
| `SPEECH_SOFT_MS` / `SPEECH_SOFT_HANG_MS` | `6000` / `320` | 长句的软断句 |
| `SPEECH_MAX_MS` | `15000` | 硬上限 |
| `SPEECH_PREROLL_MS` | `600` | 起音前置音频 |
| `SPEECH_WARMUP` | `1` | 启动时后台加载全部模型，避免第一句等 20 秒 |
| `HF_HUB_OFFLINE` | 未设置 | 权重已在 `models/` 时设为 `1`，避免启动去连 Hugging Face |

## 4. 排障

| 现象 | 处理 |
|---|---|
| 选择后提示翻译服务未启动 | sidecar 没在 `sidecar-url` 上监听；先看日志是否 `listening on` |
| 只有嘟声，字幕是 hello | `SPEECH_ENGINE=mock`，或 PyTorch 是 CPU/未装模型却回退失败。应看到 `engine=cuda` |
| 原声和译文一起响 | 前端不是最新构建。译文轨 `source=translation` 必须单独播放，并把该成员麦克风 `enabled=false` |
| 进会完全没有原声 | 远端画面被静音且音频总线没播麦克风。原声应在未选翻译时由对方的 `<video>` 播放 |
| 说「你好」听到 thank you | 旧的 Whisper 路径会在静音上猜「谢谢」。当前应是 SenseVoice；确认日志有 `loading SenseVoice` |
| 断句很碎、一句话被拆成好几段 | `SPEECH_HANG_MS` 被调小了，或 `SPEECH_VAD=energy` 在噪声里误判。先看日志有没有 `VAD: silero` |
| 长句只翻了后半段 | **12 秒以前**的旧行为（6 秒硬切 + 0.4 秒断句）。确认 sidecar 是新版本：日志应有 `translator ready: Qwen2.5-1.5B-Instruct` 或 `translator: Opus-MT` |
| 噪声环境识别很差 | 少了抗混叠：确认 SFU 是新构建（`PcmAudio.Downsampler`），并装 `noisereduce`；日志 `noisereduce unavailable` 说明在用内置谱减 |
| 字幕有了但没声音 | CosyVoice 没装好，或 TTS 队列积压时丢了语音（日志 `TTS backlog: dropped the oldest sentence`）。字幕是故意优先的 |
| 声音发闷、像电话 | 旧版本用零阶保持升采样。新版本是线性插值，需要更新 SFU |
| 第一句很慢 | 设 `SPEECH_WARMUP=1`（默认开），日志会打印 `warmup asr/mt/tts ok` |
| 英文说了没有中文声音 | `models/qwen2.5-1.5b-instruct` 且 `models/cosyvoice-300m-sft` 都要在 |
| 显存不够 | `SPEECH_MT=marian` 换成 Opus-MT 可省 3 GB；多路会排队，不要为每路再起一个 sidecar |

日志位置：sidecar 标准输出；SFU 搜 `translating` 和 `translation sidecar`。
