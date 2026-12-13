# Fola Voice Bridge

将运行在家里 macOS 上的 **Google Antigravity 实时语音模式（Fola / Gemini Live）** 桥接到手机与蓝牙耳机，支持出门在外 **4G/5G 移动网络低延迟直连（实测 IPv6 P2P 约 30ms）**、**Mac 零串音进程级音频隔离**、**按住说话（PTT）与口袋离线语音唤醒**，以及 **免 Root 安卓单 VPN（海外代理 + 内嵌 Tailscale）共存**。

> **背景**：Antigravity 官方 Voice Mode（Fola）目前仅限本地会话，暂未在 Remote Control 网页端或手机端开放。本项目不修改官方客户端二进制，仅基于官方 CLI（`agy`）的 `ANTIGRAVITY_MIC` 协议与 Tailscale 私有网络构建完整端到端方案。

---

## 整体架构

```text
[蓝牙耳机 / 手机麦与扬声器]
        │  16kHz 60ms 上行 + 24kHz 下行 + 硬件 AEC/NS + 待机静默抑制
        ▼
[Android 原生客户端 Fola 语音 (或 Web 端)]
        │  WSS (https://<your-mac>.<your-tailnet>.ts.net/voice)
        ▼
[免 Root 单 VPN：sing-box for Android (SFA v1.14+)]
  ├── 海外流量 ──────────────► 代理订阅节点（Clash / V2Ray / sing-box）
  ├── 国内流量 ──────────────► 直连（geosite-cn / geoip-cn）
  └── Tailnet 流量 (ts-ep) ──► WireGuard IPv6/IPv4 P2P 直连（~30ms，无直连时自动回落 Funnel）
        │
        ▼
[家里 Mac：Tailscale Serve / Funnel] ──► http://127.0.0.1:8765
        │
        ▼
[Fola Voice Bridge (FastAPI + uvicorn)]
  ├── 门控引擎 GateController（PTT 按住说话 / 离线 faster-whisper 唤醒 / 15s 自动休眠）
  └── AgyDirectAudioHub (127.0.0.1:24715, JETSKI-AUDIO/1)
        │  独立进程级 TCP 音频流，完全不占用 macOS 系统声卡
        ▼
[官方 Antigravity CLI (`agy` /voice live)]
```

---

## 核心特性与工程亮点

1. **进程级独立音频通道，Mac 100% 零串音**
   - 通过官方 `agy` 的 `ANTIGRAVITY_MIC` 环境变量连接本地 [direct_audio_hub.py](direct_audio_hub.py)（实现 `JETSKI-AUDIO/1` 帧协议：16kHz 单声道上行麦克风流 + 24kHz 帧化下行扬声器流与 `'C'` 打断清空指令）。
   - **完全不需要 BlackHole 或切换 macOS 系统默认输入输出设备**——Mac 上正常看视频、开会与手机 Fola 通话彻底隔离。
2. **仅作用于 Fola 的静默门控（不影响微信/电话）**
   - 默认处于 **闭麦待机**（向 Fola 输出静音帧，手机端待机静默抑制 0 KB/s 上传）。
   - **按住说话（PTT）**：手机大对讲键、蓝牙耳机播放/暂停键（`MediaSession`）随按随说。
   - **口袋离线语音唤醒**（[wake_engine.py](wake_engine.py)）：Mac 本地离线 `faster-whisper-base` 检测 `Hey Google / 嗨谷歌` 等唤醒词，带 `repetition_penalty` 防幻觉循环；唤醒响「叮咚」，静默 15 秒或说「闭麦」响「嘟咚」回到待机。
3. **跨网稳定性与抗延迟优化**
   - 解决 Tailscale Funnel 转发 WebSocket 时因 RFC6455 协议级 PING/PONG 触发周期性断连的问题：双端禁用协议层 Ping（见 [run_server.py](run_server.py)），改用应用层 JSON 心跳 + 25s 接收看门狗与自动重连。
   - 手机端直接采集 16kHz / 60ms 帧（零重采样开销），配合硬件 `AcousticEchoCanceler` / `NoiseSuppressor` 与 Android 12+ `setCommunicationDevice` 蓝牙耳机热切换。
4. **免 Root 安卓单 VPN 共存 + IPv6 30ms 直连**
   - 解决 Android 只能同时开一个 `VpnService`（日常海外代理与 Tailscale 冲突）的痛点：提供 [sfa/generate_sfa_config.py](sfa/generate_sfa_config.py)，一键将任意 Clash/V2Ray/sing-box 订阅与 **sing-box 1.14+ 原生 `tailscale` Endpoint** 融合为单份 SFA 配置。
   - 配合家庭路由器开启 IPv6，手机 5G（原生公网 IPv6）与家里宽带可绕过双方 IPv4 CGNAT 直接建立国内 IPv6 P2P 隧道（实测从海外中继 ~388–1000ms 降至约 **31ms**）。

---

## 目录结构

| 路径 | 说明 |
| --- | --- |
| [server.py](server.py) / [run_server.py](run_server.py) | FastAPI + WebSocket 语音桥接服务端与无头 `agy` 生命周期管理 |
| [direct_audio_hub.py](direct_audio_hub.py) | `ANTIGRAVITY_MIC` (`JETSKI-AUDIO/1`) 进程级独立双向音频 Hub |
| [wake_engine.py](wake_engine.py) | 基于本机离线 `faster-whisper` 的低误触发唤醒词识别器 |
| [static/](static/) | 零依赖 Web 端回退页面（`AudioWorklet` + 语音唤醒） |
| [android-app/](android-app/) | 原生 Java 安卓客户端（零 Gradle 依赖，单脚本编译 APK） |
| [sfa/](sfa/) | sing-box for Android (SFA v1.14+) 单 VPN 融合配置生成器与指南 |
| [tests/](tests/) | `AgyDirectAudioHub` 协议单元测试 |

---

## 快速开始

### 1. 前置条件（Mac 端）

- macOS 13+，已安装并登录官方 **Antigravity CLI (`agy`)**（先在终端手动运行一次 `agy` 完成首次条款确认）。
- Python 3.11+（推荐使用 `uv` 或 `venv`）。
- 已安装并登录 [Tailscale](https://tailscale.com/)。

### 2. 安装并启动 Mac 音频桥服务端

```bash
git clone https://github.com/airesearchjishengyin/fola-voice-bridge.git
cd fola-voice-bridge

python3 -m venv .venv
.venv/bin/pip install -e .
./start.sh
```

首次启动会在项目根目录自动生成权限为 `0600` 的访问令牌文件 `.bridge_token`（**切勿泄露或提交到 Git**）。

### 3. 通过 Tailscale Serve / Funnel 暴露 `/voice`

```bash
tailscale serve --bg --set-path /voice http://127.0.0.1:8765
# 如需在未开 Tailscale 客户端时也能从公网访问，再开启 Funnel：
tailscale funnel --bg --set-path /voice http://127.0.0.1:8765
```

查看分配给你的 HTTPS 地址（形如 `https://<your-mac>.<your-tailnet>.ts.net/voice`）：

```bash
tailscale serve status
```

### 4. 连接手机端（任选一种）

- **方式 A（推荐）：原生安卓 App**
  - 按 [android-app/README.md](android-app/README.md) 编译并安装 `fola-voice.apk`；
  - 打开 App → 设置 → 填入你的 `https://<your-mac>.<your-tailnet>.ts.net/voice` 与 `.bridge_token` 内容即可使用。
- **方式 B：手机浏览器直开**
  - 直接访问 `https://<your-mac>.<your-tailnet>.ts.net/voice/` 并填入访问令牌。

### 5. （强烈推荐）出门 5G 低延迟优化：SFA 单 VPN + 家里路由器开 IPv6

如果你的安卓手机日常需要开代理访问海外网络，同时又想在 4G/5G 下以 ~30ms 延迟直连家里 Mac，请查看完整指南：[sfa/README.md](sfa/README.md)。

---

## 运行单元测试

```bash
.venv/bin/python -m unittest discover -s tests -v
```

---

## 免责声明与许可证

- 本项目仅作为个人音频路由与开发辅助工具，需配合你本人已合法授权登录的 Antigravity CLI 与 Tailscale 账号使用。
- 仓库采用 [MIT License](LICENSE) 开源。
