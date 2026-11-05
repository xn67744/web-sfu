# webrtc-sip-gateway-demo

`webrtc-sip-gateway` 的独立演示工程，用于在**不启动完整 SFU** 的情况下验证 SIP 注册与呼叫信令。

现行产品路径是：SFU `SipBridgeService` + 可选本库。日常开会、联调房间请用 `webrtc-sfu-server`，不必先跑本 demo。

产品部署与 SIP 启用步骤见 [操作手册](../../../docs/OPERATION.md)。

---

## 1. 内容

```text
src/main/java/sipserver/com/
  executer/starter/ApplicationStarter.java   # 启动入口
  core/sip/controller/TestController.java    # 简易控制/试验逻辑
```

依赖本地的 `webrtc-sip-gateway` 以及其 JAIN-SIP 栈。

---

## 2. 构建与运行

```bash
# 仓库根一次编齐（含本 demo）；JDK 17/21
mvn -DskipTests package
# 或只编本模块及其依赖：
# mvn -pl webrtc-sfu-module-java/webrtc-sip-gateway-demo -am package
# 按 ApplicationStarter / 配置运行主类（具体参数以源码与本地日志目录为准）
```

运行前准备：

- 可绑定的本地 IP/端口
- 若测注册：可用的 SIP 域名、账号、密码
- 日志目录可写（网关会写 sip client 日志）

---

## 3. 何时使用本模块

| 场景 | 建议 |
|---|---|
| 改 JainSipClient / MessageBuilder | 可先在本 demo 复现信令，再接入 SFU |
| 验证房间内 sipCall、媒体、录制 | 用 SFU + 前端 / `SipBridgeIntegrationTest` |
| 生产部署 | **不要**单独部署本 demo 当 SIP 服务 |

---

## 4. 与 SFU 测试的关系

SFU 的 `SipBridgeIntegrationTest` 自带 UAS，不依赖本 demo，也不依赖真实 FreeSWITCH。本 demo 更适合人工对着 PBX 点呼叫、看 REGISTER/INVITE 是否符合预期。
