# MTI SFU 操作手册

面向部署、联调与日常使用。架构细节见 [DESIGN.md](../webrtc-sfu-module-java/webrtc-sfu-server/docs/DESIGN.md)。

> 交付给最终用户（不会部署、只想开会的人）请给 **[使用手册](MTI-SFU使用手册.docx)**：图文版，25 张界面截图，逐功能讲"点哪里、看到什么、为什么"。

---

## 1. 环境准备

| 组件 | 要求 |
|---|---|
| JDK | 17 或 21（推荐 21） |
| Maven | 3.8+ |
| Node.js | 18+（仅前端） |
| 网络 | TCP **8092**（HTTP/WS）；UDP **40000–40999**（媒体） |
| 浏览器 | Chrome / Edge 最新版；非 localhost 采集需 **HTTPS** |

云主机 / 跨网：**必须**配置 `sfu.ice.announced-ip` 为对端可达的 IP。对称 NAT 需 TURN。

---

## 2. 安装与启动

### 2.1 编译服务端（仓库根）

```bash
# 含 SIP 桥接（默认）
mvn -DskipTests package

# 不含 SIP
mvn -DskipTests -DskipSip package
```

产物：`webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar`

### 2.2 启动 SFU

```bash
java -jar webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar \
  --sfu.ice.announced-ip=<本机可达 IP>
```

本机开发可省略 `announced-ip`。健康检查：`http://127.0.0.1:8092/actuator/health`  
内置测试页：`http://127.0.0.1:8092/`

### 2.3 启动会议前端（开发）

```bash
cd webrtc-sfu-module-web
npm install
npm run dev
# → http://localhost:5173/?room=demo
```

Vite 已将 `/ws`、`/api` 代理到 `8092`。局域网访问时 Vite `host: true`，用本机 IP 打开即可。

### 2.4 Android 客户端（开会 + 话机）

工程：[`webrtc-sfu-module-android`](../webrtc-sfu-module-android/README.md)（Android Studio / Gradle，**不**进 Maven reactor）。

1. 启动 SFU（同上）。模拟器 WebSocket 填 `ws://10.0.2.2:8092/ws`；真机填可达 IP。
2. Join 房间 → Publish A/V（协议 v2，与 Web 相同）。
3. 话机：服务端开启 `sfu.sip.enabled=true` 后，在 App 拨号盘点 **SIP Call**（走 `sipCall` → SipBridge → `webrtc-sip-gateway`）。挂断用 **SIP Hangup**。
4. 直连 PBX 的 REGISTER 骨架在模块 `sip-ua`（Maven `android-jain-sip-ri`）；完整媒体仍推荐经 SFU 桥，勿再引入已删除的 `easysip-master` / RestComm AGPL SDK。

### 2.5 生产静态资源 + Nginx

```bash
cd webrtc-sfu-module-web
npm run build          # 站点根路径 /
# 或挂在子路径 /sfu/：
npm run build:sfu
```

把 `dist/` 交给 Nginx；**强刷**后确认加载的是新 `main-*.js`。

示例（站点根）：

```nginx
server {
  listen 443 ssl;
  server_name sfu.example.com;
  root /var/www/sfu-web/dist;

  location / {
    try_files $uri $uri/ /index.html;
  }
  location /ws {
    proxy_pass http://127.0.0.1:8092;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
  }
  location /api/ { proxy_pass http://127.0.0.1:8092; }
  location /whip/ { proxy_pass http://127.0.0.1:8092; }
  location /whep/ { proxy_pass http://127.0.0.1:8092; }
}
```

子路径 `/sfu/` 时：用 `build:sfu`，并保证静态资源与 `try_files` 落在 `/sfu/` 下，`/ws` 仍反代到 SFU。

---

## 3. 会议室日常操作

### 3.1 加入会议

1. 打开 `http://localhost:5173/?room=demo`（或生产 URL）。
2. 大厅填写昵称、房间号；按需开摄像头 / 麦克风。
3. 「连接设置」：服务器留空走当前站点代理；直连他机填 `主机:8092`。
4. 点「加入房间」。

顶部状态应出现「订阅 connected」一类提示。

### 3.2 底部控件

| 按钮 | 作用 |
|---|---|
| 麦克风开/关 | 发布或取消本端麦克风 |
| 摄像头开/关 | 发布或取消摄像头 |
| 背景效果 | `关 → 虚化 → 虚拟背景` 循环（仅本端摄像头） |
| 共享屏幕 | 屏幕轨；结束共享会自动停止发布 |
| 录制房间 | 需权限；录制文件在服务端 `recordings/` |

快捷键：`M` 麦克风，`V` 摄像头。

### 3.3 布局

| 模式 | 说明 |
|---|---|
| 宫格 | 所有画面平铺；每人一路音频由独立播放通道输出 |
| 演讲者 | 主画面跟随固定/发言人，下方为其他成员 |
| 影院 | 见 §4 |

### 3.4 成员与聊天

- 侧栏「成员」：显示轨道来源（camera / mic / screen / cinema 等）。
- 「发言中」：房间内**当前最大声**的一人（设计如此，不是只允许一人开麦）。
- 「开麦 / 未开麦」：是否发布了音频轨。
- 聊天：文本广播到房间。

### 3.5 远端画面操作（悬停）

暂停、画质（自适应 / 原画 / 转码档）、录制该人、快照、固定到主画面、全屏。

### 3.6 多人语音如何确认

1. 每个说话端底部为「麦克风开」。
2. 听的一方侧栏对应成员为「开麦」；说话时可能出现「发言中」（仅一人）。
3. **在听的一端听**，说话端听不到自己是正常的。
4. 若只听到一人：确认已部署含 `RemoteAudioBus` 的前端并强刷；宫格模式下再对比试一次。

---

## 4. 影院模式

### 4.1 进入 / 退出

- 有发布权限的成员点顶部「影院」开启；自己成为房主。
- 观众摄像头默认关闭，麦克风保持共享。
- 「结束影院」或房主离开后，模式结束；观众可恢复摄像头。

### 4.2 房主播放

| 方式 | 操作 |
|---|---|
| 本地文件 | 选 mp4/webm 等 →「播放」（浏览器 `captureStream` 推流） |
| 网络流 | 填 `http(s)://…flv|.m3u8`、`rtsp://` 等 →「播放」（服务端 ingest） |
| 阅读文档 | 选 `.docx` 或 `.txt` →「开始朗读」。`tools/speech-translate` 里的 MMS 语音合成后，由房主推一路音频，其他人听到同一段朗读；舞台显示正文，当前读到的字是黄底，已经读过的字保持黄色 |

阅读文档使用 sidecar 里的 CosyVoice（FunAudioLLM，和 FunASR 同一套语音模型）流式合成，不使用 Windows 系统语音。权重在 `models/cosyvoice-300m-sft`，普通话音色是「中文女」。音频按短句边生成边播放，高亮跟着已经播出的声音走。听众的高亮比房主晚约 0.2 秒，用来对齐网络播放。超过 2 万字时只朗读前面的部分。点「停止」结束朗读。

纯 `rtmp://` 可能不被内置解码器支持：可改 HTTP-FLV/HLS，或配置 `sfu.ingest.ffmpeg-path` 做 RTMP→HLS 中继。

### 4.3 观众侧现象

- 主舞台：电影画面；未开播时显示「等待房主播放电影」。
- 下方成员条：其他成员头像/摄像头（语音走统一远端音频总线）。
- 点「播放」后若第一次只有声音无画面：强刷最新前端；服务端会请求关键帧。仍不行再重进房间。

### 4.4 停止

房主点「停止」结束当前影片；「结束影院」退出影院模式。

---

## 5. 人物背景虚化 / 虚拟背景

- 仅作用于**本端摄像头**；在发布前本地处理，SFU 只转发结果。
- 按钮「背景效果」：`关 → 虚化 → 虚拟背景`。
- 资源位于前端 `public/mediapipe/`（本地，不依赖外网 CDN）。
- 失败时会自动关闭并提示；控制台可搜 `[bg-effect]`。

---

## 6. 外部推拉流与接入

### 6.1 WHIP 推流

```bash
ffmpeg -re -i input.mp4 -c:v libvpx -c:a libopus \
  -f whip "http://127.0.0.1:8092/whip/demo?name=cam1"
```

OBS 等也可使用 WHIP 插件，URL 同上（房间名换成实际房间）。

### 6.2 WHEP 拉流

`POST /whep/{room}`，Body 为 SDP offer；可带 `?peerId=` 指定发布者，默认可跟随发言人。

### 6.3 房间内「接入外部流」

会议室「更多」→ 填 URL 或 `media/` 目录文件名 →「接入」。  
权限：`ingest`。录制目录默认 `recordings/`。

---

## 7. SIP（可选）

1. 编译时不要 `-DskipSip`。
2. 配置示例：

```yaml
sfu.sip:
  enabled: true
  local-ip: 192.168.1.10
  domain: pbx.example.com:5060
  username: sfu
  password: secret
  video: false
  incoming-room: demo
sfu.ice.announced-ip: 192.168.1.10
```

3. 对端须支持 **WebRTC 媒体**（ICE + DTLS-SRTP）。与真实 FreeSWITCH 的完整联调仍可能受限，见根 README「已知限制」。

会议室「更多」可外呼；`sipFollow` 可选发送自己或发言人画面。

---

## 8. 实时语音翻译（中英）

架构、信令字段、模型目录和完整部署见 **[TRANSLATION.md](TRANSLATION.md)**。日常启动：

1. 与 SFU 同机启动 sidecar（须是 CUDA 版 PyTorch，不能用 PyPI 默认的 CPU 包）：

```bash
cd tools/speech-translate
python -m pip install torch==2.11.0+cu128 --index-url https://download.pytorch.org/whl/cu128
python -m pip install -r requirements-gpu.txt
powershell -File download-models.ps1      # Ubuntu / macOS: bash download-models.sh
python server.py
```

日志应是 `engine=cuda`。`SPEECH_ENGINE=mock` 只有提示音。

2. 启动 SFU。`sfu.translation.sidecar-url` 默认 `ws://127.0.0.1:9108/v1/stream`，只给 SFU 连，不要暴露到公网。
3. 会议成员列表里对**对方**选择语言。默认听原声；选了译文就只放译文。选回「原声」恢复。对方要已开麦。

现在脚本下好的权重是「对方说中文，听英文」。英文说、听中文还要另放 `opus-mt-en-zh` 和中文配音模型，见翻译文档 §1.1。

---

## 9. 鉴权（生产建议）

```yaml
sfu.auth:
  secret: "足够长的随机串"
  api-key: "管理接口密钥"
  token-ttl: 12h
```

- `secret`：加入房间须令牌；`POST /api/tokens`（带 `X-Api-Key`）签发。
- `api-key`：`/api/**` 需请求头 `X-Api-Key`。

大厅「连接设置」填写令牌。

---

## 10. 常用 REST

| 接口 | 说明 |
|---|---|
| `GET /api/server` | 负载与编解码 |
| `GET /api/rooms`、`GET /api/rooms/{id}` | 房间 |
| `DELETE /api/rooms/{id}/peers/{peerId}` | 踢人 |
| `POST /api/rooms/{id}/recording` | 房间录制 |
| `POST /api/rooms/{id}/ingest` | 接入流 `{url,name?,loop?}` |
| `GET /api/tracks/{trackId}/snapshot` | JPEG 快照 |
| `POST /api/tokens` | 入会令牌 |
| `POST /api/rooms/{id}/sip` | SIP 外呼 |

完整 WebSocket 方法表见 DESIGN §8。

---

## 11. 排障清单

| 现象 | 排查 |
|---|---|
| 加不进房 / 一直转圈 | Nginx 是否反代 `/ws`；浏览器 Network 是否有 WS 101；大厅服务器地址是否正确 |
| 有信令无媒体 | `announced-ip`、防火墙 UDP 40000–40999、是否需 TURN |
| 非本机打不开摄像头 | 是否 HTTPS / 安全上下文 |
| 只能听到一个人 | 前端是否最新（`RemoteAudioBus`）；侧栏是否「开麦」；在听的一端验证 |
| 选了翻译没有声音，或原声和译文叠在一起 | 见 [TRANSLATION.md](TRANSLATION.md) §4。先确认 sidecar 日志是 `engine=cuda`，页面已刷新到会显示「只播放译文」的版本 |
| 影院只有声音无画面 | 部署最新前端并强刷；等关键帧或重进房；确认房主确实点了播放 |
| RTMP 播不了 | 换 FLV/HLS，或配置 `sfu.ingest.ffmpeg-path` |
| 背景效果失败 | `mediapipe` 静态资源是否随站点发布；控制台 `[bg-effect]` |
| 录制找不到 | 工作目录下 `recordings/`；进程用户写权限 |

服务端日志关注：`publishes`、`subscriber offer`、`key frame`、`ingest`。  
前端控制台关注：`[sfu]`、`[cinema]`、`[bg-effect]`。

---

## 12. 测试命令

```bash
cd webrtc-sfu-module-java/webrtc-sfu-server
mvn test                    # 含 native 集成测试
mvn test -Pno-native-tests  # 跳过 native
```

双人联调：两个浏览器窗口（或普通 + 隐私）同一 `?room=`；或产品页 + `/demo/index.html`；或浏览器 + Android App 同一房间。
