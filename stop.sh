#!/usr/bin/env bash
set -euo pipefail
pkill -f "run_server.py" || true
pkill -f "uvicorn server:app --host 127.0.0.1 --port 8765" || true
echo "Fola Voice Bridge stopped."
