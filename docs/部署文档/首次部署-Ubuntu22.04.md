# 首次部署指南（Ubuntu 22.04，非 Docker）

面向把本仓库首次装到 **Ubuntu 22.04.x LTS** 服务器的运维同学。  
本文默认：**跳过 SIP**、启用 **实时翻译 sidecar** 与 **3D recon sidecar**、用 **Nginx** 托管前端。

| 项 | 约定 |
|---|---|
| 代码目录 | `/app/webrtc_sfu/webrtc-sfu`（按实际修改） |
| 运行目录 | `/app/webrtc_sfu/mti-sfu` |
| 前端静态 | `/var/www/sfu-web` |
| SFU | TCP `18092`（本机 `8092` 已被 `inspection-nginx` 占用）；媒体 UDP `40000`–`40999` |
| 翻译 sidecar | 本机 `127.0.0.1:9108`（勿对公网） |
| 3D recon sidecar | 本机 `127.0.0.1:9200`（勿对公网） |
| 对外入口 | Nginx `443`（HTTPS） |

相关深入文档：[OPERATION.md](../OPERATION.md)、[TRANSLATION.md](../TRANSLATION.md)、[RECON-3D.md](../RECON-3D.md)。

---

## 0. 环境检查

```bash
# 已验证可用组合示例：JDK 21 + Maven 3.6.3+ + Node 18+
java -version
mvn -v
node -v
nvidia-smi          # 两个 GPU sidecar 需要；无卡只能跑 mock/synthetic
python3 --version   # 建议 3.10+
hostname -I         # 记下可达 IP，后面填 announced-ip
```

| 组件 | 要求 |
|---|---|
| JDK | 17 或 21（推荐 21） |
| Maven | 3.6.3+（建议 3.8+；构建失败可升 3.9.x） |
| Node.js | 18+（仅构建前端） |
| GPU | NVIDIA 驱动；翻译约 6–7 GB 显存；3D 另占显存 |
| 网络 | 放行 TCP 443（或 18092）+ UDP 40000–40999 |

确认仓库完整，并切到与开发机相同的分支。当前开发分支是 **`feature/recon-3d`**（远程 `origin/feature/recon-3d`，Gitee `https://gitee.com/longsanduan/webrtc-sfu.git`）。`download-models.sh` 在这个分支上；停在别的分支时目录里只有 `download-models.ps1`。

```bash
cd /app/webrtc_sfu/webrtc-sfu
git fetch origin
git checkout feature/recon-3d
git pull origin feature/recon-3d
git branch -vv
# 应看到 * feature/recon-3d ... [origin/feature/recon-3d]

ls pom.xml recon-sidecar webrtc-sfu-module-web
ls tools/speech-translate/download-models.sh
```

本地已装好的 `.venv` 是未跟踪文件，切换分支不会删掉，不必重装 torch。若 `git checkout` 因本地改动失败，先看 `git status`，确认没有要保留的修改后再 `git stash`，切换完成后再 `git stash pop`。

下文用变量，按需改一次即可：

```bash
export REPO=/app/webrtc_sfu/webrtc-sfu
export SFU_IP=<本机可达IP>          # 云主机填公网或对端可达地址
export AUTH_SECRET='足够长的随机串'  # SFU 与 recon 共用
export API_KEY='管理接口密钥'
```

---

## 1. 安装系统依赖

```bash
sudo apt update
sudo apt install -y openjdk-21-jdk maven nginx curl \
  python3 python3-venv python3-pip ffmpeg libgl1 libegl1

# Node.js 20（若尚未安装）
curl -fsSL https://deb.nodesource.com/setup_20.x | sudo -E bash -
sudo apt install -y nodejs

java -version && mvn -v && node -v && ffmpeg -version | head -1
```

国内服务器访问 `files.pythonhosted.org` 很容易 `Read timed out`。装两个 sidecar 之前先改 pip 源，并拉长超时。venv 自带 pip 22 即可，**先不要**执行 `python -m pip install -U pip`（镜像写好之前会去官方源，同样超时）。

```bash
mkdir -p ~/.pip
cat > ~/.pip/pip.conf <<'EOF'
[global]
index-url = https://pypi.tuna.tsinghua.edu.cn/simple
trusted-host = pypi.tuna.tsinghua.edu.cn
timeout = 1000
retries = 10
EOF
export PIP_DEFAULT_TIMEOUT=1000
```

清华源不通时，把 `index-url` 换成下面之一：

- `https://mirrors.aliyun.com/pypi/simple/`（同时改 `trusted-host`）
- `https://mirrors.cloud.tencent.com/pypi/simple`

`torch` 的 CUDA 包不在这些镜像里，后面安装时单独指定 PyTorch 官方源。

---

## 2. 编译 SFU（跳过 SIP）

切换分支或拉取代码后用 `clean`，避免 `target/` 里留下旧分支的 class。

```bash
cd /app/webrtc_sfu/webrtc-sfu
git branch --show-current
git pull
mvn -DskipTests -DskipSip clean package
```

`git branch` 应显示 `feature/recon-3d`。产物：

`webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar`

需要 SIP 时去掉 `-DskipSip`，并另行配置 `sfu.sip.*`（见 [OPERATION.md](../OPERATION.md) §7）。

拷到运行目录。运行目录与源码目录同级，不在 Git 仓库里。jar 由 `java -jar` 读取，保持 `-rw-r--r--` 即可，不要 `chmod +x`。

```bash
mkdir -p /app/webrtc_sfu/mti-sfu/{bin,config,recordings,media,logs}
cp /app/webrtc_sfu/webrtc-sfu/webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar \
  /app/webrtc_sfu/mti-sfu/bin/webrtc-sfu-server.jar
ls -lh /app/webrtc_sfu/mti-sfu/bin/webrtc-sfu-server.jar
```

---

## 3. 写入 SFU 生产配置

当前这台服务器（`192.168.0.170`，三个进程同机）可直接使用同目录的 [application-prod.yml](application-prod.yml)，上传到 `/app/webrtc_sfu/mti-sfu/config/application-prod.yml`。其它机器把其中的 `announced-ip` 改成自己的可达 IP。下面是等价的手工写入方式。

```bash
sudo tee /app/webrtc_sfu/mti-sfu/config/application-prod.yml >/dev/null <<EOF
server:
  # 本机 inspection-nginx 已映射宿主机 8092，SFU 使用 18092
  port: 18092

sfu:
  ice:
    announced-ip: ${SFU_IP}
    min-port: 40000
    max-port: 40999
    # 对称 NAT / 企业网客户端可在此配置 TURN：
    # client-servers:
    #   - urls: ["turn:turn.example.com:3478"]
    #     username: user
    #     credential: pass

  auth:
    secret: "${AUTH_SECRET}"
    api-key: "${API_KEY}"
    token-ttl: 12h

  recording:
    dir: /app/webrtc_sfu/mti-sfu/recordings
  ingest:
    media-dir: /app/webrtc_sfu/mti-sfu/media
    ffmpeg-path: ffmpeg

  translation:
    enabled: true
    sidecar-url: ws://127.0.0.1:9108/v1/stream
    chunk-ms: 200

  reconstruction:
    enabled: true
    sidecar-url: http://127.0.0.1:9200
    token: ""
    max-sessions: 1
    timeout-ms: 8000
    auto-pin: true

  sip:
    enabled: false
EOF
```

云主机 / NAT 后 **必须** 填对 `announced-ip`，否则常见「能进房、无画面」。本机填 `192.168.0.170`。

### 前台启动

三个进程各开一个终端，不要放在同一个窗口里。启动顺序：翻译 → 3D → SFU。jar 通过 `--spring.config.additional-location` 加载外部配置，同名项覆盖 jar 内的 `application.yml`。

```bash
# 终端 1：翻译 sidecar（:9108，仅本机）
cd /app/webrtc_sfu/webrtc-sfu/tools/speech-translate
source .venv/bin/activate
python server.py
# 期望：listening on ws://127.0.0.1:9108/v1/stream engine=cuda

# 终端 2：3D recon sidecar（:9200，仅本机）
cd /app/webrtc_sfu/webrtc-sfu/recon-sidecar
bash scripts/run_dev.sh
# 另开终端：curl http://127.0.0.1:9200/healthz

# 终端 3：SFU（:18092）
cd /app/webrtc_sfu/mti-sfu
java -Xms512m -Xmx2g \
  -jar /app/webrtc_sfu/mti-sfu/bin/webrtc-sfu-server.jar \
  --spring.config.additional-location=file:/app/webrtc_sfu/mti-sfu/config/application-prod.yml
# 另开终端：curl http://127.0.0.1:18092/actuator/health
```

`8092` 已被容器 `inspection-nginx`（`0.0.0.0:8092->92/tcp`）占用，不要停该容器，也不要再把 SFU 绑回 `8092`。3D 侧车连本机 SFU，`recon-sidecar/config.yaml` 应为：

```yaml
sfu:
  base_url: "http://127.0.0.1:18092"
  ws_url: "ws://127.0.0.1:18092/ws"
  announced_ip: "127.0.0.1"
```

端口被占用时先查再停掉旧的 SFU 进程，不要结束 `docker-proxy`：

```bash
ss -ltnp | grep 18092
```

---

## 4. 安装并启动翻译 sidecar（`:9108`）

**务必进入虚拟环境**（提示符应有 `(.venv)`）。先完成 §1 的 `~/.pip/pip.conf`。不要升级 pip，不要用系统 `/usr/bin/pip`。

下列命令已在 Ubuntu 22.04 上验证：先配清华源，再从 PyTorch 官方源装 `2.11.0+cu128`（加长超时），业务依赖走镜像。

```bash
cd "$REPO/tools/speech-translate"
python3 -m venv .venv
source .venv/bin/activate
export PIP_DEFAULT_TIMEOUT=1000

# CUDA 版 torch。--index-url 只作用于这一条，不要改成无 +cu128 的 CPU 包。
# 中途 Read timed out：原命令再执行，已下完的 wheel 会复用缓存。
python -m pip install --default-timeout=1000 --retries 20 \
  torch==2.11.0+cu128 \
  --index-url https://download.pytorch.org/whl/cu128

# 走 ~/.pip/pip.conf 里的清华源
python -m pip install --default-timeout=1000 --retries 10 -r requirements-gpu.txt

python -c "import torch; print(torch.__version__, torch.cuda.is_available())"
# 期望: 2.11.0+cu128 True

bash download-models.sh
deactivate
```

`vits-cmn` 与其它 Hugging Face 文件一样走 `hf-mirror.com`。服务器访问不了 `huggingface.co` 时，不要改回脚本里的官方地址。中断后直接再执行 `bash download-models.sh`，已完整的文件会打印 `SKIP`。

仍超时见文末「附录 C」。

显存约 6 GB 时，启动前可加 `SPEECH_MT=marian`（用 Opus-MT 代替 Qwen）。

前台试跑：

```bash
cd "$REPO/tools/speech-translate"
source .venv/bin/activate
python server.py
# 看到: listening on ws://127.0.0.1:9108/v1/stream engine=cuda
```

systemd 单元：

```bash
sudo tee /etc/systemd/system/mti-speech-translate.service >/dev/null <<'EOF'
[Unit]
Description=MTI Speech Translate Sidecar
After=network.target

[Service]
Type=simple
WorkingDirectory=/app/webrtc_sfu/webrtc-sfu/tools/speech-translate
ExecStart=/app/webrtc_sfu/webrtc-sfu/tools/speech-translate/.venv/bin/python server.py
Restart=on-failure
RestartSec=5
Environment=SPEECH_HOST=127.0.0.1
Environment=SPEECH_PORT=9108
# Environment=SPEECH_MT=marian

[Install]
WantedBy=multi-user.target
EOF
```

仅验证 SFU 接通、暂不下模型时（同样要在 `.venv` 里，依赖走清华源）：

```bash
source .venv/bin/activate
python -m pip install --default-timeout=1000 -r requirements.txt
SPEECH_ENGINE=mock python server.py
```

详解见 [TRANSLATION.md](../TRANSLATION.md)。

---

## 5. 安装并启动 3D recon sidecar（`:9200`）

先完成 §1 的 `~/.pip/pip.conf`。`setup_linux.sh` 会执行 `pip install --upgrade pip` 并安装 PyTorch；没有国内源和加长超时，同样会在 `files.pythonhosted.org` 超时。

```bash
cd "$REPO/recon-sidecar"

# 若脚本从 Windows 拷贝过，先去掉 CRLF
sed -i 's/\r$//' scripts/*.sh

export PIP_DEFAULT_TIMEOUT=1000
# 脚本内部升级 pip / 装依赖会走清华源；torch 仍从 cu124 官方源安装
bash scripts/setup_linux.sh --install-deps
```

`setup_linux.sh` 结束时会打印 `done. next:`。接着拉取 VGGT 源码。直接让脚本去 `git clone` GitHub 时，国内服务器常见 `curl 56` / `early EOF`。用下面这条已在 Ubuntu 22.04 上克隆成功的命令（约 62 MB）：

```bash
cd "$REPO/recon-sidecar"
# 只有上次克隆中断、目录不完整时才删除；已经克隆成功不要删
# rm -rf third_party/vggt-main
git -c http.version=HTTP/1.1 -c http.postBuffer=524288000 \
  clone --depth 1 --branch main \
  https://github.com/facebookresearch/vggt.git third_party/vggt-main
```

看到 `Resolving deltas: 100%` 后下载权重。这台服务器访问不了 `huggingface.co`，必须走镜像。脚本发现 `third_party/vggt-main/vggt` 已存在会跳过克隆，只下 `facebook/VGGT-1B`（`model.safetensors` 约 4.7 GB）：

```bash
cd "$REPO/recon-sidecar"
export HF_ENDPOINT=https://hf-mirror.com
bash scripts/fetch_third_party.sh
# 只要源码、先不下载权重：bash scripts/fetch_third_party.sh --skip-weights
```

正常结束的两行是 `third_party/vggt-main already present` 和 `done. third_party/ is git-ignored`。核对：

```bash
ls -lh third_party/vggt-weights/model.safetensors
```

脚本在 `pip install torch` 处超时：多执行一次上面的 `setup_linux.sh`（缓存可复用）。仍失败则手动装 CUDA torch 后再跑脚本（脚本发现已安装会跳过重复下载的大包，或直接 `--skip-torch` 仅当只要合成点云）：

```bash
cd "$REPO/recon-sidecar"
source .venv/bin/activate
python -m pip install --default-timeout=1000 --retries 20 \
  torch --index-url https://download.pytorch.org/whl/cu124
deactivate
export PIP_DEFAULT_TIMEOUT=1000
bash scripts/setup_linux.sh --install-deps
```

配置要点（编辑 `config.yaml`，或用环境变量覆盖）：

```yaml
auth:
  secret: "<与 SFU AUTH_SECRET 相同>"

sfu:
  base_url: "http://127.0.0.1:18092"
  ws_url: "ws://127.0.0.1:18092/ws"
  announced_ip: "<与 SFU_IP 相同>"

# 先验证链路可用 synthetic；有 GPU+权重后再改 vggt_window / mast3r_slam
reconstructor:
  kind: synthetic
```

前台试跑：

```bash
cd "$REPO/recon-sidecar"
bash scripts/run_dev.sh
# 后台: bash scripts/run_dev.sh --background
curl http://127.0.0.1:9200/healthz
```

systemd 单元（把路径 / IP / secret 换成实际值）：

```bash
sudo tee /etc/systemd/system/mti-recon.service >/dev/null <<EOF
[Unit]
Description=MTI Recon 3D Sidecar
After=network.target

[Service]
Type=simple
WorkingDirectory=${REPO}/recon-sidecar
ExecStart=${REPO}/recon-sidecar/scripts/run_dev.sh
Restart=on-failure
RestartSec=5
Environment=RECON_CONFIG=${REPO}/recon-sidecar/config.yaml
Environment=RECON_SFU__BASE_URL=http://127.0.0.1:18092
Environment=RECON_SFU__ANNOUNCED_IP=${SFU_IP}
Environment=RECON_AUTH__SECRET=${AUTH_SECRET}

[Install]
WantedBy=multi-user.target
EOF
```

详解见 [RECON-3D.md](../RECON-3D.md) 与 [recon-sidecar/README.md](../../recon-sidecar/README.md)。

---

## 6. SFU systemd 与启动顺序

建议顺序：**翻译 → recon → SFU**。

```bash
sudo tee /etc/systemd/system/mti-sfu.service >/dev/null <<'EOF'
[Unit]
Description=MTI WebRTC SFU
After=network.target mti-speech-translate.service mti-recon.service
Wants=mti-speech-translate.service mti-recon.service

[Service]
Type=simple
WorkingDirectory=/app/webrtc_sfu/mti-sfu
ExecStart=/usr/bin/java -Xms512m -Xmx2g \
  -jar /app/webrtc_sfu/mti-sfu/bin/webrtc-sfu-server.jar \
  --spring.config.additional-location=file:/app/webrtc_sfu/mti-sfu/config/application-prod.yml
Restart=on-failure
RestartSec=5
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
EOF

sudo systemctl daemon-reload
sudo systemctl enable --now mti-speech-translate mti-recon mti-sfu

curl -s http://127.0.0.1:18092/actuator/health
curl -s http://127.0.0.1:9200/healthz
```

日志：

```bash
journalctl -u mti-sfu -f
journalctl -u mti-speech-translate -f
journalctl -u mti-recon -f
```

---

## 7. 构建前端并配置 Nginx

```bash
cd "$REPO/webrtc-sfu-module-web"
npm install
npm run build          # 站点根路径 /
# 挂子路径 /sfu/ 时用: npm run build:sfu

sudo mkdir -p /var/www/sfu-web
sudo rsync -a --delete dist/ /var/www/sfu-web/
```

Nginx 示例（证书路径按实际修改；内网可先 `listen 80`）：

```bash
sudo tee /etc/nginx/sites-available/sfu >/dev/null <<'EOF'
server {
  listen 443 ssl http2;
  server_name sfu.example.com;

  ssl_certificate     /etc/ssl/certs/sfu.crt;
  ssl_certificate_key /etc/ssl/private/sfu.key;

  root /var/www/sfu-web;
  index index.html;

  location / {
    try_files $uri $uri/ /index.html;
  }

  location /ws {
    proxy_pass http://127.0.0.1:18092;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_read_timeout 3600s;
  }

  location /api/  { proxy_pass http://127.0.0.1:18092; }
  location /whip/ { proxy_pass http://127.0.0.1:18092; }
  location /whep/ { proxy_pass http://127.0.0.1:18092; }
}
EOF

sudo ln -sf /etc/nginx/sites-available/sfu /etc/nginx/sites-enabled/sfu
sudo nginx -t && sudo systemctl reload nginx
```

非 localhost 采集摄像头/麦克风需要 **HTTPS**（或安全上下文）。

---

## 8. 防火墙

```bash
sudo ufw allow 22/tcp
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw allow 40000:40999/udp
# 不要对公网开放 18092 / 9108 / 9200（除非明确需要直连调试）
sudo ufw enable
sudo ufw status
```

云厂商安全组同步放行：**443/TCP**（或调试用 18092）+ **40000–40999/UDP**。

---

## 9. 验收清单

| 步骤 | 操作 | 期望 |
|---|---|---|
| SFU 健康 | `curl http://127.0.0.1:18092/actuator/health` | UP |
| 翻译 | `journalctl -u mti-speech-translate` | `engine=cuda` |
| 3D | `curl http://127.0.0.1:9200/healthz` | `gpu.available` 等正常 |
| 开会 | 两浏览器打开 `https://<域名>/?room=demo` | 互看互听 |
| 翻译功能 | 成员列表对对方选语言 | 译文轨 / 字幕 |
| 3D 功能 | 「更多 → 3D 实时重建」 | 房间出现 `recon-*` 画面 |

常见问题：

| 现象 | 排查 |
|---|---|
| 能进房无画面 | `announced-ip`、UDP 40000–40999、是否需 TURN |
| 加不进房 / WS 失败 | Nginx `/ws` 是否 Upgrade；大厅服务器地址 |
| 非本机打不开摄像头 | 是否 HTTPS |
| 翻译只有提示音 | 装成了 CPU 版 torch，或 `SPEECH_ENGINE=mock` |
| 3D 卡片不显示 | `sfu.reconstruction.enabled=true` 且已重启 SFU |
| 录制找不到 | `/app/webrtc_sfu/mti-sfu/recordings` 权限与工作目录 |

---

## 10. 一键顺序回顾

```bash
# 1) 系统依赖见 §1，并写入 ~/.pip/pip.conf（清华源）。不要 pip install -U pip。
export PIP_DEFAULT_TIMEOUT=1000

# 2) 编译
cd /app/webrtc_sfu/webrtc-sfu && mvn -DskipTests -DskipSip package

# 3) 翻译 sidecar
cd tools/speech-translate
python3 -m venv .venv && source .venv/bin/activate
python -m pip install --default-timeout=1000 --retries 20 \
  torch==2.11.0+cu128 --index-url https://download.pytorch.org/whl/cu128
python -m pip install --default-timeout=1000 --retries 10 -r requirements-gpu.txt
python -c "import torch; print(torch.__version__, torch.cuda.is_available())"
bash download-models.sh && deactivate

# 4) 3D sidecar（依赖 §1 的 pip 镜像）
cd /app/webrtc_sfu/webrtc-sfu/recon-sidecar
sed -i 's/\r$//' scripts/*.sh
export PIP_DEFAULT_TIMEOUT=1000
bash scripts/setup_linux.sh --install-deps
git -c http.version=HTTP/1.1 -c http.postBuffer=524288000 \
  clone --depth 1 --branch main \
  https://github.com/facebookresearch/vggt.git third_party/vggt-main
export HF_ENDPOINT=https://hf-mirror.com
bash scripts/fetch_third_party.sh

# 5) 前端
cd /app/webrtc_sfu/webrtc-sfu/webrtc-sfu-module-web && npm i && npm run build
sudo rsync -a --delete dist/ /var/www/sfu-web/

# 6) 写 application-prod.yml、三个 systemd、Nginx、防火墙后
sudo systemctl enable --now mti-speech-translate mti-recon mti-sfu
```

---

## 附录 A：升级 / 重新发布

```bash
cd "$REPO"
git pull   # 或重新同步代码
mvn -DskipTests -DskipSip package
sudo cp webrtc-sfu-module-java/webrtc-sfu-server/target/webrtc-sfu-server-2.0.0-SNAPSHOT.jar \
  /app/webrtc_sfu/mti-sfu/bin/webrtc-sfu-server.jar
sudo systemctl restart mti-sfu

cd webrtc-sfu-module-web && npm i && npm run build
sudo rsync -a --delete dist/ /var/www/sfu-web/
# 浏览器强刷，确认加载新的 main-*.js
```

sidecar 依赖或模型变更时，进入对应目录重新 `pip install` / `download-models.sh` / `fetch_third_party.sh`，再 `systemctl restart` 对应服务。

## 附录 B：目录与端口一览

```text
/app/webrtc_sfu/webrtc-sfu/          源码
/app/webrtc_sfu/mti-sfu/bin/                    SFU jar
/app/webrtc_sfu/mti-sfu/config/                 application-prod.yml
/app/webrtc_sfu/mti-sfu/recordings/             录制
/app/webrtc_sfu/mti-sfu/media/                  接入媒体文件
/var/www/sfu-web/                    前端 dist

18092/tcp  SFU HTTP/WS（本机；8092 已被 inspection-nginx 占用）
9108/tcp   翻译 sidecar（本机）
9200/tcp   recon sidecar（本机）
40000-40999/udp  WebRTC 媒体
443/tcp    Nginx 对外
```

## 附录 C：pip 安装 torch 超时（`Read timed out`）

典型日志：`torch-2.11.0+cu128-....whl` 已下完大半，随后在 `cuda-bindings` / `files.pythonhosted.org` 报：

`ReadTimeoutError: HTTPSConnectionPool(...): Read timed out.`

这是**网络慢/中断**，不是包损坏。按 §1 配好清华源后，用 §4 的命令重试即可；已下完的 wheel 会走 pip 缓存，不必从头下载 800MB。

```bash
cd /app/webrtc_sfu/webrtc-sfu/tools/speech-translate
source .venv/bin/activate
export PIP_DEFAULT_TIMEOUT=1000

# 确认没有在用官方 PyPI（应打印清华或你改过的镜像）
python -m pip config get global.index-url

python -m pip install --default-timeout=1000 --retries 20 \
  torch==2.11.0+cu128 \
  --index-url https://download.pytorch.org/whl/cu128

python -c "import torch; print(torch.__version__, torch.cuda.is_available())"
python -m pip install --default-timeout=1000 --retries 10 -r requirements-gpu.txt
```

仍卡在 `cuda-bindings` 时：同一条 `pip install torch...` 再跑几次，或临时挂代理 `export HTTPS_PROXY=http://代理:端口` 后重试。

注意：

- 不要执行 `python -m pip install -U pip`，venv 自带 pip 22 够用。
- 不要改成无 `+cu128` 的 `pip install torch`，那是 CPU 包。
- recon 超时同样处理，索引换成 cu124：  
  `python -m pip install --default-timeout=1000 --retries 20 torch --index-url https://download.pytorch.org/whl/cu124`
