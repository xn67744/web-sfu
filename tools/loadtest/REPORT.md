# SFU 并发压力测试报告（2026-11-22）

## 1. 测试环境与口径

| 项 | 值 |
|---|---|
| 机器 | Windows，Intel i9-13900HX，32 逻辑核，47.7 GB 内存（测试期间空闲 3.9–7.5 GB） |
| JDK / Maven | Java 21.0.7 / Maven 3.8.1（`JAVA_HOME` 需指向 `C:\Program Files\Java\jdk-21`） |
| 服务 | `mvn clean package -DskipTests -DskipSip` 生成的 jar，独立实例 `java -Xmx8g -jar ... --server.port=8093`，基线 0 房间 0 人 |
| 客户端 | webrtc-java 0.20.0 真实 PeerConnection（复用 `src/test/java/.../TestClient.java`），合成高熵 I420 `320×180@10fps`，发布端 `autoSubscribe=false`，每房间 1 个观众订阅全部轨 |
| 画质口径 | **发布码率上限**：高 2500 kbps / 中 1200 kbps / 低 600 kbps（与 `Lobby.vue`、`Room.vue` 的“码率上限”一致）；订阅端 `800/300` 为服务端转码档 |
| 稳态窗口 | 编码爬坡约 5–8 秒，统计取 `t > 6s` 的 1 Hz 采样均值 |
| CPU 口径 | `Get-Process` 采样 SFU 进程 CPU / 32 核，100% = 32 核满载 |

## 2. 实测结果

入向码率为 `/api/server` 的 `ingressBitrateBps`；解码帧/秒为所有观众 `VideoTrack` sink 的总帧数。

| 场景 | 规模 | 画质/订阅 | 入向码率 | SFU CPU 均值/峰值 | 解码帧/秒 | 结论 |
|---|---|---|---|---|---|---|
| A04-high | 1 房 × 4 路 | 高 / auto | 9.0 Mbps | 0.8% / 1.0% | 41 | 正常 |
| A08-high | 1 房 × 8 路 | 高 / auto | 18.6 Mbps | 0.9% / 1.3% | 73 | 正常，8 路全解码 |
| A16-high | 1 房 × 16 路 | 高 / auto | 36.9 Mbps | 3.9% / 4.4% | 4 | SFU 正常，单观众解码崩 |
| A08-mid | 1 房 × 8 路 | 中 / auto | 9.4 Mbps | 0.5% / 0.6% | 65 | 正常 |
| A16-mid | 1 房 × 16 路 | 中 / auto | 18.8 Mbps | 3.6% / 4.3% | 8 | SFU 正常，单观众解码受限 |
| A08-low | 1 房 × 8 路 | 低 / auto | 4.5 Mbps | 0.2% / 0.4% | 30 | 正常 |
| A32-low | 1 房 × 32 路 | 低 / auto | 18.2 Mbps | 4.0% / 4.6% | 2 | SFU 正常，单观众解码受限 |
| A08-high-t800 | 1 房 × 8 路 | 高 / 转码 800k | 18.6 Mbps | 1.3% / 1.6% | 87 | 转码使 CPU 约 +45% |
| A08-high-t300 | 1 房 × 8 路 | 高 / 转码 300k | 18.5 Mbps | 0.9% / 1.4% | 80 | 转码开销低于 800k 档 |
| R05x04-high | 5 房 × 4 路 | 高 / auto | 46.6 Mbps | 5.0% / 5.6% | 165 | 5 个观众均收到画面 |
| R10x04-high | 10 房 × 4 路 | 高 / auto | 72.2 Mbps | 6.5% / 7.5% | 17 | SFU 稳定，客户端过载 |
| R10x04-low | 10 房 × 4 路 | 低 / auto | 23.3 Mbps | 4.5% / 5.0% | 60 | 稳定 |
| R20x04-low | 20 房 × 4 路 | 低 / auto | 42.2 Mbps | 5.4% / 7.4% | 75 | 80 路轨稳定 |
| rooms200 | 200 房 × 1 人，无媒体 | — | 0 | — | — | 0 错误，堆 1.38 GB，402 线程 |

32 路高清场景在压测客户端出现过 `Output closed` 与 m-line 顺序错误（客户端自身并发上限），服务端日志无异常，未计入上表。

## 3. 容量标准（建议值）

**单房间同时开启的摄像头画面**（服务端 32 核 / ≥8 GB 堆、合成 320×180@10fps 口径）：

| 画质 | 建议上限 | 硬上限 | 依据 |
|---|---|---|---|
| 高 2500 kbps | **8 路/房** | 16 路 | 8 路 18.6 Mbps、CPU <1.5%、观众全解码；16 路 36.9 Mbps 时单观众解码失效 |
| 中 1200 kbps | **16 路/房** | 32 路 | 16 路 18.8 Mbps、CPU 3.6%；按带宽 32 路约 38 Mbps |
| 低 600 kbps | **32 路/房** | 受配置 8 轨/人、100 人/房约束 | 32 路 18.2 Mbps、CPU 4% |

**每个观众**：同一台客户端稳定解码约 **8 路高清**（或 16 路中标清）。超过后本机解码线程/网卡先到瓶颈，SFU 侧指标仍正常——生产环境应通过只订阅可见画面（分页/语音激励）规避。

**房间数**：

- 实测 **200 个并发房间（200 人，仅信令）0 错误**，堆约 1.38 GB，即约 6.5 MB/房、约 2 线程/房。
- 配置上限 `sfu.session.max-rooms=1000`、`max-peers-per-room=100`。线性外推 1000 房约需 6.5 GB 堆、约 2000 线程，需相应调大 `-Xmx` 与系统线程/句柄限制。
- 带媒体时实测 **20 房 × 4 路低画质（80 路）** 与 **10 房 × 4 路高清（40 路）** 均稳定；建议单实例按 **200–300 房** 规划并留 50% 余量，具体取决于每房实际路数与是否转码。

**配置硬上限**（`application.yml`）：每 peer 8 轨、每房 100 人、共 1000 房、发布码率上限 2500 kbps、无空间 simulcast（仅 L1T3 时间层）。

## 4. 重要限制

1. 转发路径主要吃网卡，测试规模下 SFU CPU 峰值仅 7.5%（≈2.4/32 核）；**转码才是 CPU 大头**。本次转码测试画面只有 320×180，真实 720p/1080p 转码必须重测后才能给出转码并发数。
2. 测试为单机回环 + 合成高熵帧 + 无音频；公网丢包、音频混音、终端解码、真实摄像头熵值都会改变结论。建议正式验收时用多台压测机分布式打流。
3. Windows 下 `/api/server` 的 `systemLoad` 恒为 -1，CPU 改用进程采样。
4. 高负载下“解码帧掉到 0”而 `ingressKbps` 与 `subscriptions` 稳定，是**压测客户端单机解码上限**，不是服务端丢流；排查时不要误判。

## 5. 复现与日志索引

```powershell
# 0) 构建（仓库根目录，JDK 21）
mvn clean package -DskipTests -DskipSip
cd webrtc-sfu-module-java/webrtc-sfu-server
mvn -DskipTests -DskipSip test-compile
mvn -DskipSip dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile=../../tools/loadtest/cp.txt

# 1) 启动独立压测实例（不要把 PID 以外的输出写进 pid 文件）
java -Xmx8g -jar target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar --server.port=8093 --sfu.ice.announced-ip=127.0.0.1

# 2) 全量套件 / 单场景
powershell -ExecutionPolicy Bypass -File tools/loadtest/run-all.ps1
powershell -ExecutionPolicy Bypass -File tools/loadtest/run-scenario.ps1 -Label my-test -Rooms 1 -Publishers 8 -Viewers 1 -Quality high -Duration 20
```

日志与排查入口（均在 `tools/loadtest/logs/`）：

| 文件 | 内容 |
|---|---|
| `scenario-<Label>.log` | 场景原始 stdout：启动参数、建连进度、1 Hz 指标 CSV、`LOAD done errors=N` |
| `metrics-<Label>.json` | 场景参数 + 逐秒样本 + `errors[]`，适合机器比对 |
| `cpu-<Label>.csv` | SFU 进程 1 Hz CPU（`cpu_percent`、`cpu_cores`） |
| `load-server-stdout.log` / `load-server-stderr.log` | 服务端日志，查 `WARN/ERROR`、`left room`、`negotiation timeout` |
| `scenario-rooms200.log` / `metrics-rooms200.json` | 200 房间信令压测 |
| `load-server.pid` | 压测服务 PID，供 CPU 采样脚本使用 |

排查顺序：先看场景日志的 `errors` 数量与 JSON `errors[]` → 再看 `ingressKbps`/`decodedFramesDelta` 判断是服务端丢流还是客户端解码 → 最后用 `cpu-*.csv` 与服务端日志确认 SFU 负载和异常。
