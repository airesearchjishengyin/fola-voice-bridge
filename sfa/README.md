# sing-box for Android (SFA v1.14+) 单 VPN 融合方案

解决安卓（免 Root）只能同时运行一个 `VpnService` 的限制：在一份 SFA 配置中同时承载：

1. **海外代理节点**：将你的 Clash YAML / V2Ray Base64 / sing-box JSON 订阅转为 `proxy`（自动测速 `auto` + 手动选节点）；
2. **内嵌 Tailscale Endpoint (`ts-ep`) + MagicDNS (`ts-dns`)**：访问家里 Mac（`100.64.0.0/10`、`fd7a:115c:a1e0::/48` 及你的 `.ts.net` 域名）直走 WireGuard P2P，跳过海外 Funnel 中继；
3. **国内直连**：`geosite-cn` / `geoip-cn` 与局域网私有段直接走本地蜂窝/Wi-Fi 出口。

> **关键设计**：`ts-ep` 设置了 `"detour": "proxy"`。根据 sing-box 官方文档，Tailscale Endpoint 的 Dial 字段**仅控制控制面（`controlplane.tailscale.com`）登录与心跳**，不影响实际 WireGuard UDP 打洞——因此国内网络下既能顺畅登录 Tailscale，又能在具备 P2P 条件时走国内直连。

---

## 1. 准备客户端与校验工具

- **Android**：从 [SagerNet/sing-box Releases](https://github.com/SagerNet/sing-box/releases) 下载 **v1.14.0 及以上版本**（`SFA-<version>-arm64-v8a.apk`）；
- **iPhone / iPad（iOS）**：直接在 App Store 安装官方 **sing-box (SFI)**，可直接导入本脚本生成的同一份单 VPN JSON 配置（导入后同样在 `Tools > Endpoints` 完成一次 Tailscale 授权即可，目前尚未在 iPhone 真机实测）；
- **（可选）Mac 本机校验**：下载 `sing-box-<version>-darwin-arm64.tar.gz`，解压后把 `sing-box` 放到 `sfa/bin/sing-box`。

## 2. 一键生成融合配置（零密钥回显）

在 Mac 终端运行（脚本不会在终端回显你的订阅链接、节点密码或 Tailscale Auth Key，输出文件默认权限 `0600`）：

```bash
python3 sfa/generate_sfa_config.py \
  --sub-url "你的代理订阅链接" \
  --tailnet-suffix ".your-tailnet.ts.net" \
  --push
```

常用参数说明：
- `--input-file /path/to/clash.yaml`：改用本地已保存的 Clash YAML / sing-box JSON / 订阅文本，不联网拉取；
- `--tailnet-suffix`：可选；填你的 Tailnet MagicDNS 后缀（如 `.tail12345.ts.net`）作为双保险规则，不填也会由 `preferred_by: ts-dns` 自动接管 MagicDNS；
- `--ts-auth-key "tskey-auth-..."`：可选；在 [Tailscale Keys](https://login.tailscale.com/admin/settings/keys) 生成 Reusable Auth Key 后传入即可免手动登录；**不传也能用**，启动 SFA 后在 `工具 > 端点` 点登录链接授权一次即可；
- `--push`：通过 `adb push` 自动推送到手机 `/sdcard/Download/fola-sfa.json`。

## 3. 手机端导入与授权

1. 打开 **sing-box (SFA)** → **配置（Profiles）** → `+` → **手动创建（Create Manually）** → **类型** 选 **本地（Local）** → **导入** `/sdcard/Download/fola-sfa.json` 并保存；
2. 切回 **仪表（Dashboard）**，打开主开关；
3. 若未填 `auth_key`，点底部 **工具（Tools）** → **端点（Endpoints）**（或在 **日志** 页找到 `https://login.tailscale.com/...` 链接），浏览器登录授权一次即可；
4. 直接打开 **Fola 语音**，原有 `https://<your-mac>.<your-tailnet>.ts.net/voice` 地址**无需修改**，会自动经由 MagicDNS 切上内嵌 Tailscale 隧道。

## 4. 关键进阶：5G 下打通 ~30ms 国内直连（开启家里路由器 IPv6）

实测中，国内宽带 IPv4 多处于光猫 + 运营商 CGNAT 多层 NAT 下，移动/联通/电信 5G IPv4 也多为对称 CGNAT，会导致双侧 IPv4 P2P 打洞失败并回落到海外 DERP（延迟 400–1000ms）。

**0 元根治方案**：
1. 手机 5G 默认已带公网 IPv6（如 `2409:...`）；
2. 登录家里路由器管理后台（如 `http://192.168.1.1` 或二级路由器管理页）→ 开启 **IPv6**（二级路由器可选“自动获取”或“桥接/透传”）；
3. 在 Mac 运行 `tailscale netcheck` 确认出现 `IPv6: yes, [240e:...]`，随后在手机纯 5G 流量下于 Mac 执行：
   ```bash
   tailscale ping android-sfa
   ```
   看到 `via [2409:...]:<port> in ~30ms` 即代表国内 IPv6 P2P 直连打通。

## 常见问题

- **Wi-Fi 切到 5G 后偶发连不上或延迟变高**：这是 SFA 内嵌 `tsnet` 切换底层网卡时的常见现象，在 sing-box 仪表页把主开关关闭等 2 秒再重新打开即可重新绑定 5G 网卡。
- **想临时切回原代理 App**：关闭 SFA、打开原代理 App 即可，`Fola 语音` 会自动通过同一域名回落到 Tailscale Funnel，无需修改任何配置。
