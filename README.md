<div align="center">

<img src="docs/assets/icon.png" width="118" height="118" alt="Fola Voice Bridge Icon" />

# Fola Voice Bridge

**将家里 Mac 上的 Google Antigravity 实时语音模式（Fola / Gemini Live）装进蓝牙耳机**  
出门 5G 直连 **31 ms** · Mac 进程级 **0% 串音** · 免 Root 安卓单 VPN 共存 · 原生液态极光 UI

<p>
  <a href="https://github.com/airesearchjishengyin/fola-voice-bridge/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-MIT-38bdf8?style=flat-square" alt="MIT License" /></a>
  <img src="https://img.shields.io/badge/Version-v0.7.0-818cf8?style=flat-square" alt="Version v0.7.0" />
  <img src="https://img.shields.io/badge/macOS-13%2B-0f172a?style=flat-square&logo=apple&logoColor=white" alt="macOS 13+" />
  <img src="https://img.shields.io/badge/Android-8.0%E2%80%9315-10b981?style=flat-square&logo=android&logoColor=white" alt="Android 8-15" />
  <img src="https://img.shields.io/badge/iOS-Safari%20PWA%20(Beta)-38bdf8?style=flat-square&logo=apple&logoColor=white" alt="iOS Safari PWA Beta" />
  <img src="https://img.shields.io/badge/5G%20IPv6%20P2P-31ms-22d3ee?style=flat-square" alt="31ms IPv6 P2P" />
  <img src="https://img.shields.io/badge/sing--box-SFA%201.14%2B-6366f1?style=flat-square" alt="sing-box 1.14+" />
</p>

<p>
  <b>简体中文</b> &nbsp;|&nbsp; <a href="README_EN.md">English</a>
</p>

<p>
  <a href="#-架构总览">架构总览</a> &nbsp;·&nbsp;
  <a href="#-5g-实测延迟对比">实测延迟</a> &nbsp;·&nbsp;
  <a href="#-liquid-aurora-原生安卓界面">界面预览</a> &nbsp;·&nbsp;
  <a href="#-核心工程亮点">工程亮点</a> &nbsp;·&nbsp;
  <a href="#-快速开始">快速开始</a> &nbsp;·&nbsp;
  <a href="sfa/README.md">单 VPN 低延迟指南</a>
</p>

<br />

<img src="docs/assets/hero-banner.svg" width="100%" alt="Fola Voice Bridge Hero Banner" />

</div>

---

> [!NOTE]
> **项目背景**：Google Antigravity 官方实时语音模式（**Fola**）目前仅限本地电脑会话，暂未在 Remote Control 网页端或手机端开放。本项目不修改任何官方二进制，仅基于官方 CLI（`agy`）的 `ANTIGRAVITY_MIC` 协议与 Tailscale 私有网络，打通从家里 Mac 到随身蓝牙耳机的完整低延迟双向语音链路。

---

## ✨ 为什么选择 Fola Voice Bridge

| 维度 | 传统虚拟声卡 + 公网中继方案 | **Fola Voice Bridge (v0.6.1)** |
| :--- | :--- | :--- |
| **Mac 声音隔离** | 劫持系统声卡（BlackHole），电脑看视频会串音到耳机 | **官方 `ANTIGRAVITY_MIC` 进程级独立通道，0% 串音** |
| **出门 5G 延迟** | 绕海外中继节点（~388–1044 ms），回复明显慢半拍 | **单 VPN 内嵌 Tailscale + 家用 IPv6 直连 P2P，实测 31 ms** |
| **安卓双 VPN 冲突** | 海外代理与 Tailscale 抢唯一 `VpnService`，需频繁切换或 Root | **免 Root `sing-box` (SFA 1.14+) 单 VPN 三路分流共存** |
| **交互与隐私** | 一直开麦易误触发，或需要数据线/ADB 监听 | **纯无线原生 App · 液态光球按住说话 + 离线 Whisper 口袋唤醒** |
| **跨网稳定性** | Tailscale Funnel 下 WebSocket 周期性 42s/120s 断连 | **双端禁用协议 Ping + 应用层看门狗 + 断线无缝重连** |

---

## 🏗 架构总览

<div align="center">
  <img src="docs/assets/architecture.svg" width="100%" alt="Fola Voice Bridge End-to-End Architecture" />
</div>

---

## ⚡ 5G 实测延迟对比

在真实中国移动 5G 蜂窝网络 ↔ 家里中国电信宽带（光猫 + 二级路由器）环境下实测：

<div align="center">
  <img src="docs/assets/latency-comparison.svg" width="100%" alt="5G Cellular RTT Benchmark" />
</div>

> [!TIP]
> **0 元解锁 31ms 秘诀**：国内手机 5G 默认自带公网 IPv6，只要在家里路由器后台开启 IPv6（无需改光猫桥接、无需公网 IPv4），手机 5G 与家里 Mac 即可彻底绕开双侧运营商 IPv4 CGNAT，直接建立国内 IPv6 WireGuard P2P 隧道。详细步骤见 [sfa/README.md](sfa/README.md)。

---

## 🎨 Liquid Aurora 原生安卓界面

`v0.6.1` 全新升级 **液态极光球（Liquid Aurora）** 硬件加速流体界面与 **声场光环核心（Acoustic Halo Core）** 自适应桌面图标，零 WebView、零 Gradle 重依赖、支持 120Hz 高刷：

<div align="center">
  <img src="docs/assets/ui-showcase.svg" width="100%" alt="Liquid Aurora Android UI Showcase" />
</div>

- **盲操流体光球**：未连接时轻点光球直连；已连接时长按光球说话、松手闭麦，流体形态与波纹直接跟随你的实时麦音量与 Fola 下行声波。
- **极简留白 + 滑出抽屉**：主屏只保留状态胶囊、液态光球与底部双胶囊；「开启全新对话 / 重启续聊 / 立刻闭麦 / 扬声器静音 / 测试出声 / 设置」全部收进右上角 `···` 毛玻璃抽屉。
- **蓝牙耳机深度适配**：Android 12+ `setCommunicationDevice` 蓝牙热切换 + 硬件 `AcousticEchoCanceler` / `NoiseSuppressor` + `MediaSession` 耳机播放/暂停键一键开闭麦。

---

## 🔬 核心工程亮点

<details>
<summary><b>1. 进程级音频隔离：如何用 <code>ANTIGRAVITY_MIC</code> 彻底摆脱 BlackHole 串音？</b></summary>

当以 `SSH_CONNECTION` + `ANTIGRAVITY_MIC=127.0.0.1:24715` 启动官方 `agy` 时，它会主动向本地 [direct_audio_hub.py](direct_audio_hub.py) 建立两条独立 TCP 音频连接：
- **MIC 连接**：持续读取 16kHz 单声道 Int16 原始 PCM 流；
- **SPEAKER 连接**：握手 `JETSKI-AUDIO/1 speaker rate=24000`，随后按 `<BI`（5 字节头）帧协议推送 `'A'`（24kHz PCM 语音帧）与 `'C'`（打断清空缓冲指令）。

全程完全不触碰 macOS 系统默认输入输出设备，Mac 正常播放 B 站/YouTube/会议音频与手机 Fola 通话 100% 物理隔离。

</details>

<details>
<summary><b>2. 为什么跨 Tailscale Funnel 会精准在第 42s / 120s 掉线？如何根治？</b></summary>

排查发现 Tailscale Funnel 的反向代理对 WebSocket RFC6455 协议级 `PING/PONG` 控制帧存在转发限制：
- OkHttp 默认 `pingInterval(20s)` 会导致每 ~42s 断连；
- Uvicorn 默认 `--ws-ping-interval 60 --ws-ping-timeout 60` 会精准在第 120.004s 主动踢掉连接。

解决方式见 [run_server.py](run_server.py) 与 [VoiceService.java](android-app/src/com/fola/bridge/VoiceService.java)：双端彻底禁用协议层 Ping（`ws_ping_interval=None, ws_ping_timeout=None, ws_per_message_deflate=False`），统一使用应用层 JSON 心跳与 25s 接收看门狗，实测长连接稳如磐石。

</details>

<details>
<summary><b>3. 免 Root 安卓单 VPN：为什么 <code>ts-ep</code> 配 <code>detour: proxy</code> 既能国内登录又能直连 P2P？</b></summary>

在 `sing-box 1.14+` 中，原生 `tailscale` Endpoint 的 `detour` 字段**仅作用于控制面（`controlplane.tailscale.com`）的 HTTPS 登录与密钥交换**，而 WireGuard / STUN 的 UDP 套接字依然直接绑定手机物理网卡。

配合 [sfa/generate_sfa_config.py](sfa/generate_sfa_config.py) 生成的 `http_clients` + `ts-dns (preferred_by)` 规则，安卓单 VPN 得以同时承载海外代理、国内直连与 31ms 家用 IPv6 P2P。

</details>

<details>
<summary><b>4. 口袋离线唤醒与防幻觉循环（<code>faster-whisper</code>）</b></summary>

手机在待机状态下启用客户端能量门控（静默时上传 0 KB/s），检测到人声后携带 240ms 预录与 840ms 尾音发给 Mac 端 [wake_engine.py](wake_engine.py)。引擎使用本机离线 `faster-whisper-base` 识别唤醒词（默认 `Hey Google / 嗨谷歌`），启用 `repetition_penalty=1.25`、`no_repeat_ngram_size=3` 与退化重复正则过滤，杜绝空白噪声下的文字循环幻觉。

</details>

---

## 🚀 快速开始

### 第一步：前置条件（Mac 端）

- macOS 13+，已安装并登录官方 **Antigravity CLI (`agy`)**（首次请先在终端手动运行一次 `agy` 完成条款确认）
- Python 3.11+
- 已安装并登录 [Tailscale](https://tailscale.com/)

### 第二步：启动 Mac 音频桥服务

```bash
git clone https://github.com/airesearchjishengyin/fola-voice-bridge.git
cd fola-voice-bridge

python3 -m venv .venv
.venv/bin/pip install -e .
./start.sh
```

> [!IMPORTANT]
> 首次启动会自动生成权限为 `0600` 的 `.bridge_token` 鉴权令牌文件。**切勿将其泄露或提交到公开仓库。**

### 第三步：通过 Tailscale Serve / Funnel 暴露 `/voice`

```bash
tailscale serve --bg --set-path /voice http://127.0.0.1:8765
# 如需在未开 Tailscale 客户端时也能从公网无缝回落，再开启 Funnel：
tailscale funnel --bg --set-path /voice http://127.0.0.1:8765

# 查看你的专属 HTTPS 地址：
tailscale serve status
```

### 第四步：连接手机客户端（Android / iPhone 均支持）

- **Android（推荐，支持锁屏口袋唤醒）**：原生 App（`v0.6.2`）  
  按 [android-app/README.md](android-app/README.md) 使用 `./build.sh` 单脚本编译安装，打开 App 点击右上角 `···` → `连接与唤醒词设置`，填入你的 `https://<your-mac>.<your-tailnet>.ts.net/voice` 与 `.bridge_token`。
- **iPhone / iPad（零安装 iOS PWA，Beta）**：  
  1. 用 **Safari** 打开 `https://<your-mac>.<your-tailnet>.ts.net/voice/`；
  2. 点击底部 **分享** → **添加到主屏幕**，即可获得带声场光环图标的 **Liquid Aurora 全屏 App 体验**（已针对 iOS Safari 同步手势解锁 `AudioContext` 与刘海屏安全区适配）；
  3. 点击右上角 `···` 填入 `.bridge_token` 后，轻点中央液态光球即可连接，长按光球说话；
  4. **出门 5G 低延迟**：可在 App Store 安装官方 **sing-box (SFI)**，直接导入 [sfa/generate_sfa_config.py](sfa/generate_sfa_config.py) 生成的同一份单 VPN 配置。

> [!NOTE]
> **平台支持矩阵与诚实说明**
>
> | 端侧 / 平台 | 当前状态 | 说明 |
> | :--- | :--- | :--- |
> | **macOS 13+ 主机 + Android 原生 App + SFA 单 VPN** | ✅ 已实机完整验证 | 实测 5G IPv6 P2P 31ms、零串音、蓝牙热切换与 43 项回归全过 |
> | **iPhone / iPad（Safari PWA + SFI 单 VPN）** | 🧪 实验性支持（待 iPhone 真机实测） | 已完成 PWA 图标/Manifest/Service Worker、子路径 `/voice/` 与 AudioWorklet 5 采样率校验；受 iOS 网页沙盒限制，**适合亮屏按住说话**，锁屏或切后台时系统会暂停网页麦克风 |
> | **Windows / Linux 主机** | 📋 社区/规划中 | 核心音频 Hub 与唤醒引擎已跨平台，Windows 端可通过 WSL2 尝试，原生 Windows ConPTY 尚未实机验证 |

### 第五步：（推荐）出门 5G 压到 31ms：SFA 单 VPN + 路由器 IPv6

完整一键配置脚本与路由器 IPv6 指南见 👉 **[sfa/README.md](sfa/README.md)**。

---

## 📁 目录结构

```text
fola-voice-bridge/
├── server.py                  # FastAPI + WebSocket 音频桥与无头 agy 生命周期管理
├── run_server.py              # 禁用协议级 WS Ping 的生产启动入口
├── direct_audio_hub.py        # ANTIGRAVITY_MIC (JETSKI-AUDIO/1) 进程级独立音频 Hub
├── wake_engine.py             # 本机离线 faster-whisper 低误触发唤醒词识别器
├── start.sh / stop.sh         # 服务启停脚本
├── static/                    # 零依赖 Web 端回退页面（AudioWorklet）
├── android-app/               # 原生 Java 安卓客户端（v0.6.1 Liquid Aurora + 自适应图标）
├── sfa/                       # sing-box (SFA v1.14+) 单 VPN 融合配置生成器与指南
├── docs/assets/               # 图标与架构/延迟/界面视觉素材
└── tests/                     # AgyDirectAudioHub 协议单元测试
```

---

## 🧪 运行单元测试

```bash
.venv/bin/python -m unittest discover -s tests -v
```

---

## 📜 变更日志

- **v0.7.0** — 安卓客户端新增 **长按音量键唤醒 Fola（支持亮屏、跨应用与息屏三层机制）**：短按透传正常调音量、长按 0.42s 震动并唤醒/闭麦；内置息屏零权限音量步进检测 + 可选无障碍跨应用服务（绝不读取屏幕内容）
- **v0.6.3** — Web 端全面升级为 **Liquid Aurora 全屏 iOS/全平台 PWA**（含声场光环 `apple-touch-icon`、`manifest.webmanifest`、直通式 `sw.js`、iOS Safari 同步手势 `AudioContext` 解锁与 25s 看门狗），补充 iPhone/iPad 使用与平台兼容矩阵
- **v0.6.2** — 全量修复 P0/P1/P2 安全与门控缺陷（断网重连强制闭麦清缓冲、自由模式手动闭麦立即生效、废弃过期 ASR 识别、15s 静默周期检查、英文词边界防误唤醒、繁简归一、电平静默衰减、安卓重连串行化/后台停刷新/真实路由与 AEC 状态显示），新增 27 项自动化回归单测
- **v0.6.1** — 新增 **Acoustic Halo Core** 全密度安卓自适应桌面图标，重构中英文 GitHub 主页与视觉架构图
- **v0.6.0** — 安卓客户端全新升级 **Liquid Aurora（液态极光球）** 原生硬件加速流体 UI 与毛玻璃滑出抽屉
- **v0.5.0** — 新增 `sing-box` (SFA 1.14+) 单 VPN 融合配置生成器，实测 5G + 家用 IPv6 P2P 延迟降至 31ms；重构 16kHz/60ms 上行与抗 Funnel 断连机制

---

## 📄 开源协议与免责声明

- 本项目仅供个人学习、音频路由与开发辅助使用，请配合你本人合法授权登录的 Antigravity CLI 与 Tailscale 账号运行。
- 采用 [MIT License](LICENSE) 开源。如果这个项目帮到了你，欢迎点个 ⭐ **Star**！
