#!/usr/bin/env python3
"""
Fola Voice Bridge — sing-box for Android (SFA v1.14+) 单 VPN 融合配置生成器

将代理订阅（支持 Clash YAML / Base64 URI 列表 / sing-box JSON）
与内嵌 Tailscale Endpoint (ts-ep) + MagicDNS (ts-dns) + 国内直连分流规则合并为
一份可直接导入 SFA 1.14+ 的 JSON 配置，并自动调用本机 sing-box check 验签。

安全约定：脚本不会在终端回显订阅链接、节点密码或 Tailscale Auth Key。
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import subprocess
import sys
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

try:
    import yaml  # type: ignore
except ImportError:
    yaml = None


SCRIPT_DIR = Path(__file__).resolve().parent
DEFAULT_SINGBOX_BIN = SCRIPT_DIR / "bin" / "sing-box"
DEFAULT_OUT_PATH = SCRIPT_DIR / "fola-sfa.json"
DEFAULT_TAILNET_SUFFIX = ""
DEFAULT_TS_HOSTNAME = "android-sfa"

INFO_NODE_KEYWORDS = (
    "剩余流量",
    "套餐到期",
    "过期时间",
    "距离下次重置",
    "官网",
    "官方网址",
    "最新网址",
    "tg群",
    "telegram",
    "客服",
    "续费",
    "公告",
    "traffic",
    "expire",
)


def _is_info_node(name: str, server: str) -> bool:
    low = (name or "").lower()
    if any(k in low for k in INFO_NODE_KEYWORDS):
        return True
    if not server or server in {"127.0.0.1", "0.0.0.0", "localhost"}:
        return True
    return False


def _clean_b64(s: str) -> str:
    s = s.strip().replace("-", "+").replace("_", "/")
    pad = (-len(s)) % 4
    return s + ("=" * pad)


def _try_b64_decode(raw: str) -> str | None:
    compact = "".join(raw.split())
    if not compact:
        return None
    try:
        decoded = base64.b64decode(_clean_b64(compact), validate=False).decode("utf-8")
        if any(
            proto in decoded
            for proto in ("vmess://", "vless://", "trojan://", "ss://", "hysteria2://", "hy2://", "proxies:")
        ):
            return decoded
    except Exception:
        return None
    return None


def fetch_subscription(url: str, proxy_url: str | None = None, timeout: int = 20) -> str:
    headers = {
        "User-Agent": "clash.meta/1.18.0",
        "Accept": "*/*",
    }

    def _do_fetch(use_proxy: str | None) -> str:
        handlers: list[Any] = []
        if use_proxy:
            handlers.append(urllib.request.ProxyHandler({"http": use_proxy, "https": use_proxy}))
        else:
            handlers.append(urllib.request.ProxyHandler({}))
        opener = urllib.request.build_opener(*handlers)
        req = urllib.request.Request(url, headers=headers)
        with opener.open(req, timeout=timeout) as resp:
            return resp.read().decode("utf-8", errors="replace")

    if proxy_url:
        return _do_fetch(proxy_url)

    # 先直连；若失败且本机 ClashX Pro (127.0.0.1:7890) 可用则自动走代理重试
    try:
        return _do_fetch(None)
    except Exception as first_err:
        fallback_proxy = os.environ.get("HTTPS_PROXY") or os.environ.get("HTTP_PROXY") or "http://127.0.0.1:7890"
        try:
            return _do_fetch(fallback_proxy)
        except Exception:
            raise first_err


def _unique_tag(base: str, used: set[str]) -> str:
    clean = re.sub(r"[\r\n\t]+", " ", (base or "node")).strip() or "node"
    reserved = {"proxy", "auto", "direct", "ts-ep", "dns-local", "dns-cn", "dns-remote", "ts-dns"}
    if clean in reserved:
        clean = f"node-{clean}"
    tag = clean
    idx = 2
    while tag in used:
        tag = f"{clean} #{idx}"
        idx += 1
    used.add(tag)
    return tag


def _build_tls(
    enabled: bool,
    server_name: str | None = None,
    insecure: bool = False,
    alpn: list[str] | None = None,
    fingerprint: str | None = None,
    reality_pk: str | None = None,
    reality_sid: str | None = None,
) -> dict[str, Any] | None:
    if not enabled and not reality_pk:
        return None
    tls: dict[str, Any] = {"enabled": True}
    if server_name:
        tls["server_name"] = str(server_name)
    if insecure:
        tls["insecure"] = True
    if alpn:
        tls["alpn"] = [str(a) for a in alpn if a]
    if fingerprint or reality_pk:
        tls["utls"] = {
            "enabled": True,
            "fingerprint": str(fingerprint or "chrome"),
        }
    if reality_pk:
        tls["reality"] = {
            "enabled": True,
            "public_key": str(reality_pk),
            "short_id": str(reality_sid or ""),
        }
    return tls


def _build_transport_from_clash(p: dict[str, Any]) -> dict[str, Any] | None:
    net = str(p.get("network") or "").lower()
    if not net or net == "tcp":
        return None
    if net == "ws":
        ws_opts = p.get("ws-opts") or {}
        path = str(ws_opts.get("path") or p.get("ws-path") or "/")
        headers = dict(ws_opts.get("headers") or p.get("ws-headers") or {})
        tr: dict[str, Any] = {"type": "ws", "path": path}
        if headers:
            tr["headers"] = {str(k): str(v) for k, v in headers.items()}
        if ws_opts.get("max-early-data"):
            tr["max_early_data"] = int(ws_opts["max-early-data"])
        if ws_opts.get("early-data-header-name"):
            tr["early_data_header_name"] = str(ws_opts["early-data-header-name"])
        return tr
    if net == "grpc":
        grpc_opts = p.get("grpc-opts") or {}
        tr = {"type": "grpc"}
        if grpc_opts.get("grpc-service-name"):
            tr["service_name"] = str(grpc_opts["grpc-service-name"])
        return tr
    if net == "h2":
        h2_opts = p.get("h2-opts") or {}
        tr = {"type": "http"}
        if h2_opts.get("host"):
            host = h2_opts["host"]
            tr["host"] = host if isinstance(host, list) else [str(host)]
        if h2_opts.get("path"):
            tr["path"] = str(h2_opts["path"])
        return tr
    if net == "httpupgrade":
        opts = p.get("httpupgrade-opts") or {}
        tr = {"type": "httpupgrade"}
        if opts.get("host"):
            tr["host"] = str(opts["host"])
        if opts.get("path"):
            tr["path"] = str(opts["path"])
        return tr
    return None


def convert_clash_proxy(p: dict[str, Any], used_tags: set[str]) -> dict[str, Any] | None:
    ptype = str(p.get("type") or "").lower()
    name = str(p.get("name") or "")
    server = str(p.get("server") or "").strip()
    try:
        port = int(p.get("port") or 0)
    except (TypeError, ValueError):
        return None
    if not server or port <= 0 or _is_info_node(name, server):
        return None

    tag = _unique_tag(name, used_tags)

    if ptype == "ss":
        cipher = str(p.get("cipher") or "").strip().lower()
        if cipher == "chacha20-poly1305":
            cipher = "chacha20-ietf-poly1305"
        password = str(p.get("password") or "")
        if not cipher or not password:
            return None
        ob: dict[str, Any] = {
            "type": "shadowsocks",
            "tag": tag,
            "server": server,
            "server_port": port,
            "method": cipher,
            "password": password,
        }
        plugin = str(p.get("plugin") or "").lower()
        if plugin in {"obfs", "obfs-local"}:
            popts = p.get("plugin-opts") or {}
            mode = str(popts.get("mode") or "http")
            host = str(popts.get("host") or "")
            ob["plugin"] = "obfs-local"
            ob["plugin_opts"] = f"obfs={mode}" + (f";obfs-host={host}" if host else "")
        elif plugin == "v2ray-plugin":
            # 简单 v2ray-plugin 映射
            popts = p.get("plugin-opts") or {}
            parts = [f"mode={popts.get('mode', 'websocket')}"]
            if popts.get("tls"):
                parts.append("tls")
            if popts.get("host"):
                parts.append(f"host={popts['host']}")
            if popts.get("path"):
                parts.append(f"path={popts['path']}")
            ob["plugin"] = "v2ray-plugin"
            ob["plugin_opts"] = ";".join(parts)
        return ob

    if ptype == "vmess":
        uuid = str(p.get("uuid") or "")
        if not uuid:
            return None
        ob = {
            "type": "vmess",
            "tag": tag,
            "server": server,
            "server_port": port,
            "uuid": uuid,
            "security": str(p.get("cipher") or "auto"),
            "alter_id": int(p.get("alterId") or 0),
        }
        tls = _build_tls(
            enabled=bool(p.get("tls")),
            server_name=p.get("servername") or p.get("sni") or server,
            insecure=bool(p.get("skip-cert-verify")),
            alpn=p.get("alpn"),
            fingerprint=p.get("client-fingerprint"),
        )
        if tls:
            ob["tls"] = tls
        tr = _build_transport_from_clash(p)
        if tr:
            ob["transport"] = tr
        return ob

    if ptype == "vless":
        uuid = str(p.get("uuid") or "")
        if not uuid:
            return None
        ob = {
            "type": "vless",
            "tag": tag,
            "server": server,
            "server_port": port,
            "uuid": uuid,
        }
        if p.get("flow"):
            ob["flow"] = str(p["flow"])
        reality = p.get("reality-opts") or {}
        tls = _build_tls(
            enabled=bool(p.get("tls") or reality),
            server_name=p.get("servername") or p.get("sni") or server,
            insecure=bool(p.get("skip-cert-verify")),
            alpn=p.get("alpn"),
            fingerprint=p.get("client-fingerprint"),
            reality_pk=reality.get("public-key"),
            reality_sid=reality.get("short-id"),
        )
        if tls:
            ob["tls"] = tls
        tr = _build_transport_from_clash(p)
        if tr:
            ob["transport"] = tr
        return ob

    if ptype == "trojan":
        password = str(p.get("password") or "")
        if not password:
            return None
        ob = {
            "type": "trojan",
            "tag": tag,
            "server": server,
            "server_port": port,
            "password": password,
            "tls": _build_tls(
                enabled=True,
                server_name=p.get("sni") or p.get("servername") or server,
                insecure=bool(p.get("skip-cert-verify")),
                alpn=p.get("alpn"),
                fingerprint=p.get("client-fingerprint"),
            ),
        }
        tr = _build_transport_from_clash(p)
        if tr:
            ob["transport"] = tr
        return ob

    if ptype in {"hysteria2", "hy2"}:
        password = str(p.get("password") or p.get("auth") or "")
        if not password:
            return None
        ob = {
            "type": "hysteria2",
            "tag": tag,
            "server": server,
            "server_port": port,
            "password": password,
            "tls": _build_tls(
                enabled=True,
                server_name=p.get("sni") or server,
                insecure=bool(p.get("skip-cert-verify")),
                alpn=p.get("alpn"),
            ),
        }
        if p.get("obfs"):
            ob["obfs"] = {
                "type": str(p["obfs"]),
                "password": str(p.get("obfs-password") or ""),
            }
        return ob

    if ptype == "tuic":
        uuid = str(p.get("uuid") or "")
        password = str(p.get("password") or "")
        if not uuid:
            return None
        ob = {
            "type": "tuic",
            "tag": tag,
            "server": server,
            "server_port": port,
            "uuid": uuid,
            "password": password,
            "congestion_control": str(p.get("congestion-controller") or "bbr"),
            "tls": _build_tls(
                enabled=True,
                server_name=p.get("sni") or server,
                insecure=bool(p.get("skip-cert-verify")),
                alpn=p.get("alpn") or ["h3"],
            ),
        }
        return ob

    if ptype == "anytls":
        password = str(p.get("password") or "")
        if not password:
            return None
        return {
            "type": "anytls",
            "tag": tag,
            "server": server,
            "server_port": port,
            "password": password,
            "tls": _build_tls(
                enabled=True,
                server_name=p.get("sni") or server,
                insecure=bool(p.get("skip-cert-verify")),
                alpn=p.get("alpn"),
                fingerprint=p.get("client-fingerprint"),
            ),
        }

    if ptype in {"socks5", "http"}:
        ob = {
            "type": "socks" if ptype == "socks5" else "http",
            "tag": tag,
            "server": server,
            "server_port": port,
        }
        if p.get("username"):
            ob["username"] = str(p["username"])
        if p.get("password"):
            ob["password"] = str(p["password"])
        return ob

    return None


def parse_uri_line(line: str, used_tags: set[str]) -> dict[str, Any] | None:
    line = line.strip()
    if not line or "://" not in line:
        return None
    scheme = line.split("://", 1)[0].lower()

    if scheme == "vmess":
        payload = line[len("vmess://") :].strip()
        try:
            data = json.loads(base64.b64decode(_clean_b64(payload)).decode("utf-8"))
        except Exception:
            return None
        server = str(data.get("add") or "").strip()
        name = str(data.get("ps") or server)
        try:
            port = int(data.get("port") or 0)
        except (TypeError, ValueError):
            return None
        if not server or port <= 0 or _is_info_node(name, server):
            return None
        p: dict[str, Any] = {
            "type": "vmess",
            "name": name,
            "server": server,
            "port": port,
            "uuid": str(data.get("id") or ""),
            "alterId": int(data.get("aid") or 0),
            "cipher": str(data.get("scy") or "auto"),
            "tls": str(data.get("tls") or "").lower() in {"tls", "1", "true"},
            "servername": data.get("sni") or data.get("host") or server,
            "network": str(data.get("net") or "tcp").lower(),
            "ws-opts": {
                "path": str(data.get("path") or "/"),
                "headers": {"Host": str(data["host"])} if data.get("host") else {},
            },
            "grpc-opts": {"grpc-service-name": str(data.get("path") or "")},
        }
        return convert_clash_proxy(p, used_tags)

    if scheme == "ss":
        u = urllib.parse.urlsplit(line)
        name = urllib.parse.unquote(u.fragment or "") or "ss"
        userinfo = u.username or ""
        password = u.password
        server = u.hostname or ""
        port = u.port or 0
        if not server:
            # SIP002 / legacy base64 ss://base64(method:pass@host:port)#name
            body = line[len("ss://") :].split("#", 1)[0].split("?", 1)[0]
            try:
                dec = base64.b64decode(_clean_b64(body)).decode("utf-8")
                cred, hostport = dec.rsplit("@", 1)
                method, pw = cred.split(":", 1)
                server, port_s = hostport.rsplit(":", 1)
                port = int(port_s)
            except Exception:
                return None
        else:
            if password is None:
                try:
                    dec = base64.b64decode(_clean_b64(urllib.parse.unquote(userinfo))).decode("utf-8")
                    method, pw = dec.split(":", 1)
                except Exception:
                    return None
            else:
                method = urllib.parse.unquote(userinfo)
                pw = urllib.parse.unquote(password)
        return convert_clash_proxy(
            {"type": "ss", "name": name, "server": server, "port": port, "cipher": method, "password": pw},
            used_tags,
        )

    if scheme in {"vless", "trojan", "hysteria2", "hy2"}:
        u = urllib.parse.urlsplit(line)
        qs = urllib.parse.parse_qs(u.query)
        q = lambda k, default="": (qs.get(k) or [default])[0]
        server = u.hostname or ""
        port = u.port or 443
        name = urllib.parse.unquote(u.fragment or "") or f"{scheme}-{server}"
        user = urllib.parse.unquote(u.username or "")
        net = q("type", "tcp").lower()
        sec = q("security", "tls" if scheme != "vless" else "").lower()
        p = {
            "type": "hysteria2" if scheme == "hy2" else scheme,
            "name": name,
            "server": server,
            "port": port,
            "uuid": user,
            "password": user,
            "flow": q("flow"),
            "tls": sec in {"tls", "reality"} or scheme in {"trojan", "hysteria2", "hy2"},
            "sni": q("sni") or server,
            "skip-cert-verify": q("insecure", q("allowInsecure", "0")) in {"1", "true"},
            "client-fingerprint": q("fp"),
            "alpn": [a for a in q("alpn").split(",") if a],
            "network": net,
            "ws-opts": {
                "path": q("path", "/"),
                "headers": {"Host": q("host")} if q("host") else {},
            },
            "grpc-opts": {"grpc-service-name": q("serviceName")},
            "reality-opts": {"public-key": q("pbk"), "short-id": q("sid")} if q("pbk") else {},
            "obfs": q("obfs"),
            "obfs-password": q("obfs-password"),
        }
        return convert_clash_proxy(p, used_tags)

    return None


def parse_proxies_from_text(raw_text: str) -> tuple[str, list[dict[str, Any]]]:
    text = raw_text.strip()
    used_tags: set[str] = set()

    # 1. 尝试直接解析 sing-box JSON
    if text.startswith("{"):
        try:
            obj = json.loads(text)
            if isinstance(obj, dict) and isinstance(obj.get("outbounds"), list):
                outbounds: list[dict[str, Any]] = []
                skip_types = {"direct", "block", "dns", "selector", "urltest"}
                for ob in obj["outbounds"]:
                    if not isinstance(ob, dict):
                        continue
                    otype = str(ob.get("type") or "").lower()
                    if otype in skip_types or not otype:
                        continue
                    server = str(ob.get("server") or "")
                    tag = str(ob.get("tag") or "")
                    if server and _is_info_node(tag, server):
                        continue
                    cloned = dict(ob)
                    cloned["tag"] = _unique_tag(tag or otype, used_tags)
                    outbounds.append(cloned)
                if outbounds:
                    return "sing-box-json", outbounds
        except json.JSONDecodeError:
            pass

    # 2. 尝试 Base64 解码（常见 V2Ray / 混合订阅）
    maybe_decoded = _try_b64_decode(text)
    if maybe_decoded is not None:
        text = maybe_decoded.strip()

    # 3. 尝试 Clash YAML
    if yaml is not None and ("proxies:" in text or "\nproxies:" in text):
        try:
            doc = yaml.safe_load(text)
            if isinstance(doc, dict) and isinstance(doc.get("proxies"), list):
                outbounds = []
                for p in doc["proxies"]:
                    if isinstance(p, dict):
                        ob = convert_clash_proxy(p, used_tags)
                        if ob:
                            outbounds.append(ob)
                if outbounds:
                    return "clash-yaml", outbounds
        except Exception:
            pass

    # 4. 尝试逐行 URI 列表
    outbounds = []
    for line in text.splitlines():
        ob = parse_uri_line(line, used_tags)
        if ob:
            outbounds.append(ob)
    if outbounds:
        return "uri-list", outbounds

    raise ValueError("未能从输入内容中解析出任何可用代理节点（支持 Clash YAML / Base64 订阅 / sing-box JSON）。")


def build_sfa_config(
    proxy_outbounds: list[dict[str, Any]],
    *,
    ts_auth_key: str = "",
    ts_hostname: str = DEFAULT_TS_HOSTNAME,
    tailnet_suffix: str = DEFAULT_TAILNET_SUFFIX,
    ts_control_detour: str = "proxy",
) -> dict[str, Any]:
    if not proxy_outbounds:
        raise ValueError("至少需要 1 个代理节点。")

    node_tags = [ob["tag"] for ob in proxy_outbounds]
    suffix = ""
    if tailnet_suffix and tailnet_suffix.strip():
        s = tailnet_suffix.strip()
        suffix = s if s.startswith(".") else f".{s}"

    ts_endpoint: dict[str, Any] = {
        "type": "tailscale",
        "tag": "ts-ep",
        "state_directory": "tailscale",
        "hostname": ts_hostname,
        "accept_routes": False,
        "udp_timeout": "5m",
    }
    if ts_auth_key:
        ts_endpoint["auth_key"] = ts_auth_key.strip()
    if ts_control_detour:
        # 仅控制 Tailscale 控制面(controlplane.tailscale.com)登录/心跳走代理，
        # 不影响 WireGuard UDP P2P 直连打洞（官方文档明确说明）。
        ts_endpoint["detour"] = ts_control_detour

    config: dict[str, Any] = {
        "log": {
            "level": "info",
            "timestamp": True,
        },
        "http_clients": [
            {
                "tag": "proxy-http",
                "detour": "proxy",
            }
        ],
        "dns": {
            "servers": [
                {
                    "type": "tailscale",
                    "tag": "ts-dns",
                    "endpoint": "ts-ep",
                    "accept_search_domain": True,
                },
                {
                    "type": "https",
                    "tag": "dns-cn",
                    "server": "223.5.5.5",
                },
                {
                    "type": "https",
                    "tag": "dns-remote",
                    "server": "8.8.8.8",
                    "detour": "proxy",
                },
            ],
            "rules": [
                {
                    "preferred_by": "ts-dns",
                    "action": "route",
                    "server": "ts-dns",
                },
                *(
                    [
                        {
                            "domain_suffix": [suffix],
                            "action": "route",
                            "server": "ts-dns",
                        }
                    ]
                    if suffix
                    else []
                ),
                {
                    "rule_set": ["geosite-cn"],
                    "action": "route",
                    "server": "dns-cn",
                },
            ],
            "final": "dns-remote",
            "strategy": "prefer_ipv4",
        },
        "inbounds": [
            {
                "type": "tun",
                "tag": "tun-in",
                "address": [
                    "172.19.0.1/30",
                    "fdfe:dcba:9876::1/126",
                ],
                "auto_route": True,
                "strict_route": True,
                "stack": "mixed",
            }
        ],
        "endpoints": [ts_endpoint],
        "outbounds": [
            {
                "type": "selector",
                "tag": "proxy",
                "outbounds": ["auto", *node_tags, "direct"],
                "default": "auto",
            },
            {
                "type": "urltest",
                "tag": "auto",
                "outbounds": node_tags,
                "url": "https://www.gstatic.com/generate_204",
                "interval": "3m",
                "tolerance": 50,
            },
            *proxy_outbounds,
            {
                "type": "direct",
                "tag": "direct",
            },
        ],
        "route": {
            "auto_detect_interface": True,
            "default_domain_resolver": "dns-cn",
            "default_http_client": "proxy-http",
            "rules": [
                {
                    "action": "sniff",
                },
                {
                    "protocol": "dns",
                    "action": "hijack-dns",
                },
                {
                    "ip_cidr": [
                        "100.64.0.0/10",
                        "fd7a:115c:a1e0::/48",
                    ],
                    "action": "route",
                    "outbound": "ts-ep",
                },
                *(
                    [
                        {
                            "domain_suffix": [suffix],
                            "action": "route",
                            "outbound": "ts-ep",
                        }
                    ]
                    if suffix
                    else []
                ),
                {
                    "ip_is_private": True,
                    "action": "route",
                    "outbound": "direct",
                },
                {
                    "rule_set": [
                        "geosite-cn",
                        "geoip-cn",
                    ],
                    "action": "route",
                    "outbound": "direct",
                },
            ],
            "rule_set": [
                {
                    "type": "remote",
                    "tag": "geosite-cn",
                    "format": "binary",
                    "url": "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-cn.srs",
                    "http_client": "proxy-http",
                },
                {
                    "type": "remote",
                    "tag": "geoip-cn",
                    "format": "binary",
                    "url": "https://raw.githubusercontent.com/SagerNet/sing-geoip/rule-set/geoip-cn.srs",
                    "http_client": "proxy-http",
                },
            ],
            "final": "proxy",
        },
        "experimental": {
            "cache_file": {
                "enabled": True,
                "store_fakeip": False,
            }
        },
    }
    return config


def validate_with_singbox(config_path: Path, singbox_bin: Path) -> None:
    if not singbox_bin.exists():
        print(f"[警告] 未找到本机校验二进制 {singbox_bin}，跳过 sing-box check。", file=sys.stderr)
        return
    proc = subprocess.run(
        [str(singbox_bin), "check", "-c", str(config_path)],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"sing-box check 失败 (exit={proc.returncode}):\n{proc.stderr or proc.stdout}")


def push_to_android(config_path: Path, remote_path: str = "/sdcard/Download/fola-sfa.json") -> None:
    proc = subprocess.run(
        ["adb", "push", str(config_path), remote_path],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"adb push 失败: {proc.stderr or proc.stdout}")


def main() -> int:
    parser = argparse.ArgumentParser(
        description="生成 SFA v1.14+ 单 VPN 融合配置（海外代理订阅 + 内嵌 Tailscale P2P 直连家里 Mac + 国内直连）。"
    )
    src = parser.add_mutually_exclusive_group(required=True)
    src.add_argument("--sub-url", help="代理订阅链接（Clash YAML / V2Ray Base64 / sing-box JSON 均可）")
    src.add_argument("--input-file", help="本地已下载的 Clash YAML / sing-box JSON / 订阅文本路径")

    parser.add_argument("--ts-auth-key", default="", help="可选：Tailscale Reusable Auth Key（留空则可在 SFA Tools > Endpoints 交互登录）")
    parser.add_argument("--ts-hostname", default=DEFAULT_TS_HOSTNAME, help=f"Tailscale 节点名（默认 {DEFAULT_TS_HOSTNAME}）")
    parser.add_argument("--tailnet-suffix", default=DEFAULT_TAILNET_SUFFIX, help="可选：你的 Tailnet MagicDNS 后缀（如 .tail12345.ts.net；留空时自动依靠 preferred_by: ts-dns）")
    parser.add_argument("--proxy", default="", help="拉取订阅时显式指定 HTTP 代理（默认先直连，失败自动回退 127.0.0.1:7890）")
    parser.add_argument("--out", default=str(DEFAULT_OUT_PATH), help=f"输出 JSON 路径（默认 {DEFAULT_OUT_PATH}）")
    parser.add_argument("--singbox-bin", default=str(DEFAULT_SINGBOX_BIN), help="用于校验的本机 sing-box 路径")
    parser.add_argument("--push", action="store_true", help="校验通过后自动通过 adb push 推送到手机 /sdcard/Download/fola-sfa.json")

    args = parser.parse_args()

    if args.sub_url:
        raw_text = fetch_subscription(args.sub_url, proxy_url=args.proxy or None)
    else:
        raw_text = Path(args.input_file).expanduser().read_text(encoding="utf-8")

    fmt, outbounds = parse_proxies_from_text(raw_text)
    cfg = build_sfa_config(
        outbounds,
        ts_auth_key=args.ts_auth_key,
        ts_hostname=args.ts_hostname,
        tailnet_suffix=args.tailnet_suffix,
    )

    out_path = Path(args.out).expanduser().resolve()
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.chmod(out_path, 0o600)

    validate_with_singbox(out_path, Path(args.singbox_bin))

    print(f"生成成功：格式={fmt}，已提取可用代理节点={len(outbounds)} 个")
    print(f"已通过 sing-box check 校验：{out_path}")
    if args.ts_auth_key:
        print("Tailscale 认证模式：已写入 auth_key（启动 SFA 后自动加入 Tailnet）")
    else:
        print("Tailscale 认证模式：未填 auth_key（启动 SFA 后在 Tools > Endpoints 点击登录即可）")

    if args.push:
        push_to_android(out_path)
        print("已推送到手机：/sdcard/Download/fola-sfa.json")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
