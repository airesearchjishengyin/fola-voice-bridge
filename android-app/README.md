<div align="center">
  <img src="../docs/assets/icon.png" width="84" height="84" alt="Fola 语音 Icon" />
  <h1>Fola 安卓原生客户端（<code>com.fola.bridge</code>）</h1>
  <p>v0.7.0 · Liquid Aurora 液态极光球 UI · 长按音量键息屏唤醒 · Acoustic Halo Core 自适应图标</p>
</div>

原生 Java 编写的轻量级安卓客户端（无 Gradle / 重依赖，仅依赖 `okhttp` + `okio`），通过 HTTPS/WSS 连接 Mac 端的 `fola-voice-bridge` 服务。**日常运行完全不依赖 USB 数据线、ADB 或 Root 权限。**

<div align="center">
  <img src="../docs/assets/ui-showcase.svg" width="100%" alt="Liquid Aurora Android UI" />
</div>

## 功能特性

- **Liquid Aurora 原生流体界面**：全屏硬件加速 `LiquidAuroraView` 液态极光球，60–120fps 实时响应 6 种通话状态与收放音声波能量；低频次功能统一收纳至毛玻璃滑出抽屉；
- **16 kHz / 60 ms 上行 + 24 kHz 下行**：原生匹配 `ANTIGRAVITY_MIC` 协议，免服务端重采样；
- **待机静默抑制**：开启语音唤醒但未说话时上传流量为 0 KB/s，检测到人声自动携带 240ms 预录缓存与 840ms 尾音发送给 Mac 离线识别；
- **防回声与蓝牙热切换**：启用 `USAGE_VOICE_COMMUNICATION`、硬件 `AcousticEchoCanceler` / `NoiseSuppressor`，支持 Android 12+ `setCommunicationDevice` 蓝牙耳机热切换；
- **多模态交互**：中央液态光球即超大盲操按住说话（PTT）热区，支持 **长按物理音量键（默认音量下键 0.42s）唤醒/闭麦（含息屏与跨应用支持，短按自动透传正常调音量）**、蓝牙耳机播放/暂停键（`MediaSession`）一键开闭麦与口袋离线唤醒词；
- **零隐私泄露**：服务器地址与访问令牌仅保存在应用私有 `SharedPreferences`（禁用系统云备份 `allowBackup="false"`），APK 内不含任何密钥。

## 本地构建

依赖：JDK 17/21 与 Android SDK（`platforms/android-35` + `build-tools/35.0.0`）。

```bash
cd android-app
export JAVA_HOME=/path/to/jdk
export ANDROID_HOME=/path/to/android-sdk
./build.sh
```

- 首次运行会自动从 Maven Central 下载 `okhttp 3.14.9`、`okio 1.17.2` 到 `libs/`，并在本地生成仅限本机使用的签名密钥 `signing.jks`（已被 `.gitignore` 忽略）。
- 编译产物为 `build/fola-voice.apk`，可通过 `adb install -r build/fola-voice.apk` 安装到手机。

## 首次配置

1. 打开 **Fola 语音**，授予 **麦克风**、**通知** 与（如需蓝牙耳机）**附近设备/蓝牙** 权限；
2. 点击右上角 **`···`** → **连接与唤醒词设置**：
   - **广域网地址**：填写你的 Tailscale Serve/Funnel 地址，例如 `https://your-mac.your-tailnet.ts.net/voice`；
   - **访问令牌**：填写 Mac 项目根目录 `.bridge_token` 中的内容；
   - **唤醒词**：默认 `hey google,ok google,嗨谷歌,嘿谷歌,你好谷歌,fola`，可自定义。
3. （可选）通过 ADB 一次性安全注入令牌：
   ```bash
   adb shell am start -n com.fola.bridge/.MainActivity --es initial_token "$(cat ../.bridge_token)"
   ```
4. 配置完成后即可拔掉数据线，出门纯靠 4G/5G 使用。
