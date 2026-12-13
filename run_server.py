#!/usr/bin/env python3
"""Launches Fola Voice Bridge with RFC6455 protocol pings disabled.

Tailscale Funnel proxies occasionally drop/delay RFC6455 PING/PONG control frames,
which previously caused exact 40s (OkHttp) and 120s (uvicorn) disconnects.
Liveness is handled cleanly at the application layer via 5s JSON ping/pong + 250ms levels.
"""
import uvicorn

if __name__ == "__main__":
    uvicorn.run(
        "server:app",
        host="127.0.0.1",
        port=8765,
        access_log=False,
        ws_ping_interval=None,
        ws_ping_timeout=None,
        ws_per_message_deflate=False,
    )
