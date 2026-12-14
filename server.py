import asyncio
import collections
import fcntl
import json
import logging
import os
import pty
import re
import secrets
import select
import shutil
import signal
import struct
import subprocess
import sys
import termios
import threading
import time
from pathlib import Path
from typing import Any

import numpy as np
import sounddevice as sd
from fastapi import FastAPI, Header, HTTPException, Query, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles

from direct_audio_hub import AgyDirectAudioHub
from wake_engine import (
    DEFAULT_WAKE_WORDS,
    SLEEP_WORDS,
    LocalWakeWordEngine,
    SpeechUtteranceDetector,
    match_phrase,
)

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
logger = logging.getLogger("fola-bridge")

BASE_DIR = Path(__file__).resolve().parent
STATIC_DIR = BASE_DIR / "static"
TOKEN_FILE = BASE_DIR / ".bridge_token"

WIRE_SAMPLE_RATE = 24000  # 24 kHz mono Int16 PCM (~48 KB/s each direction)
WIRE_FRAME_MS = 20
WIRE_FRAME_SAMPLES = WIRE_SAMPLE_RATE * WIRE_FRAME_MS // 1000  # 480 samples


def load_or_create_token() -> str:
    env_token = os.environ.get("BRIDGE_TOKEN", "").strip()
    if env_token:
        return env_token
    if TOKEN_FILE.exists():
        tok = TOKEN_FILE.read_text(encoding="utf-8").strip()
        if tok:
            return tok
    tok = secrets.token_urlsafe(24)
    TOKEN_FILE.write_text(tok + "\n", encoding="utf-8")
    os.chmod(TOKEN_FILE, 0o600)
    return tok


BRIDGE_TOKEN = load_or_create_token()


def check_token(token: str | None) -> bool:
    if not token:
        return False
    return secrets.compare_digest(token.strip(), BRIDGE_TOKEN)


def resample_linear(samples: np.ndarray, src_rate: int, dst_rate: int) -> np.ndarray:
    if src_rate == dst_rate or samples.size == 0:
        return samples
    dst_len = max(1, int(round(samples.size * dst_rate / src_rate)))
    x_old = np.linspace(0.0, 1.0, num=samples.size, endpoint=False)
    x_new = np.linspace(0.0, 1.0, num=dst_len, endpoint=False)
    return np.interp(x_new, x_old, samples).astype(np.float32)


def find_device_by_name(name_substr: str, is_input: bool) -> dict[str, Any] | None:
    devices = sd.query_devices()
    key = "max_input_channels" if is_input else "max_output_channels"
    lower = name_substr.lower()
    for idx, dev in enumerate(devices):
        if dev[key] > 0 and lower in dev["name"].lower():
            return {"index": idx, **dev}
    return None


def list_audio_devices() -> dict[str, Any]:
    # Only re-init PortAudio if no active call is streaming
    if active_ws is None:
        try:
            sd._terminate()
            sd._initialize()
        except Exception:
            pass
    devices = sd.query_devices()
    inputs = []
    outputs = []
    for idx, dev in enumerate(devices):
        info = {
            "index": idx,
            "name": dev["name"],
            "default_samplerate": int(dev["default_samplerate"]),
            "max_input_channels": int(dev["max_input_channels"]),
            "max_output_channels": int(dev["max_output_channels"]),
        }
        if dev["max_input_channels"] > 0:
            inputs.append(info)
        if dev["max_output_channels"] > 0:
            outputs.append(info)

    bh2_out = find_device_by_name("BlackHole 2ch", is_input=False)
    bh16_in = find_device_by_name("BlackHole 16ch", is_input=True)
    default_in, default_out = sd.default.device
    return {
        "inputs": inputs,
        "outputs": outputs,
        "default_input": int(default_in) if default_in is not None else None,
        "default_output": int(default_out) if default_out is not None else None,
        "blackhole_ready": bool(bh2_out and bh16_in),
        "recommended_playback": bh2_out["name"] if bh2_out else None,
        "recommended_capture": bh16_in["name"] if bh16_in else None,
        "system_output": get_system_output_device(),
        "system_input": get_system_input_device(),
        "agy_installed": bool(find_agy_binary()),
        "voice_agent_running": agy_manager.is_running(),
    }


def find_agy_binary() -> str | None:
    found = shutil.which("agy")
    if found:
        return found
    candidate = Path.home() / ".local" / "bin" / "agy"
    if candidate.exists() and os.access(candidate, os.X_OK):
        return str(candidate)
    return None


def get_system_audio_device(kind: str) -> str | None:
    exe = shutil.which("SwitchAudioSource")
    if not exe:
        return None
    try:
        res = subprocess.run([exe, "-c", "-t", kind], capture_output=True, text=True, timeout=3)
        if res.returncode == 0:
            return res.stdout.strip()
    except Exception:
        pass
    return None


def get_system_output_device() -> str | None:
    return get_system_audio_device("output")


def get_system_input_device() -> str | None:
    return get_system_audio_device("input")


def set_system_audio_device(device_name: str, kind: str = "output") -> tuple[bool, str]:
    exe = shutil.which("SwitchAudioSource")
    if not exe:
        return False, "SwitchAudioSource 未安装"
    try:
        res = subprocess.run(
            [exe, "-s", device_name, "-t", kind],
            capture_output=True,
            text=True,
            timeout=3,
        )
        if res.returncode == 0:
            return True, res.stdout.strip() or f"已切换到 {device_name}"
        return False, (res.stderr or res.stdout).strip() or "切换失败"
    except Exception as exc:
        return False, str(exc)


def set_system_output_device(device_name: str) -> tuple[bool, str]:
    return set_system_audio_device(device_name, "output")


ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[a-zA-Z]|\x1b\][^\x07]*\x07|\x1b[()][AB012]")


class AgyVoiceManager:
    """Headless PTY controller that starts/stops `agy` CLI `/voice live` even when Mac screen is locked."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._proc: subprocess.Popen[bytes] | None = None
        self._master_fd: int | None = None
        self._reader_thread: threading.Thread | None = None
        self._tail: collections.deque[str] = collections.deque(maxlen=80)
        self._prev_input: str | None = None
        self._prev_output: str | None = None
        self._live_ready = False
        self._status_msg = "待机"
        self._start_ts = 0.0

    def is_running(self) -> bool:
        with self._lock:
            return self._proc is not None and self._proc.poll() is None

    def is_live_ready(self) -> bool:
        return self.is_running() and self._live_ready and direct_hub.mic_connected and direct_hub.speaker_connected

    def status_summary(self) -> dict[str, Any]:
        started, quota_warn = self._check_cli_log_state() if self.is_running() else (False, None)
        if started and self.is_running():
            self._live_ready = True
        if not started:
            self._live_ready = False
        msg = self._status_msg if self.is_live_ready() else "语音未接通或已结束，请重新拉起 Fola"
        if quota_warn:
            msg = f"{msg}（注意：{quota_warn}）"
        return {
            "running": self.is_running(),
            "live_ready": self.is_live_ready(),
            "quota_warning": quota_warn,
            "status_msg": msg,
            "logs": self.recent_logs()[-10:],
        }

    def recent_logs(self) -> list[str]:
        with self._lock:
            return list(self._tail)

    def _tail_text(self) -> str:
        with self._lock:
            return "\n".join(self._tail)

    def _check_cli_log_state(self) -> tuple[bool, str | None]:
        log_dir = Path.home() / ".gemini" / "antigravity-cli" / "log"
        if not log_dir.exists():
            return False, None
        started = False
        quota_warn: str | None = None
        now_local = time.localtime()
        now_sec = now_local.tm_hour * 3600 + now_local.tm_min * 60 + now_local.tm_sec
        try:
            logs = sorted(log_dir.glob("cli-*.log"), key=lambda p: p.stat().st_mtime, reverse=True)
            for p in logs:
                try:
                    created = time.mktime(time.strptime(p.stem, "cli-%Y%m%d_%H%M%S"))
                except ValueError:
                    continue
                if created < self._start_ts - 2:
                    continue
                content = p.read_text(encoding="utf-8", errors="ignore")
                last_start = content.rfind("event voice_session_start ")
                last_end = content.rfind("event voice_session_end ")
                started = last_start >= 0 and last_start > last_end
                # Only inspect the last 8 KB so stale warnings from an hour ago don't linger
                tail = content[-8192:]
                for line in reversed(tail.splitlines()):
                    if "Your quota will reset after" in line:
                        tm = re.match(r"^[IWEF]\d{4}\s+(\d{2}):(\d{2}):(\d{2})", line)
                        rm = re.search(r"Your quota will reset after ([0-9a-zA-Z]+)", line)
                        if rm:
                            recent = True
                            if tm:
                                line_sec = int(tm.group(1)) * 3600 + int(tm.group(2)) * 60 + int(tm.group(3))
                                diff = now_sec - line_sec
                                if diff > 180 or diff < -300:
                                    recent = False
                            if recent:
                                quota_warn = f"Google 语音配额暂时用满，约 {rm.group(1)} 后自动重置"
                        break
                break
        except Exception:
            pass
        return started, quota_warn

    def _write_pty(self, text: str) -> None:
        if self._master_fd is not None:
            os.write(self._master_fd, text.encode("utf-8"))

    def _read_loop(self, fd: int) -> None:
        buf = b""
        while True:
            try:
                r, _, _ = select.select([fd], [], [], 0.5)
                if not r:
                    if self._proc is None or self._proc.poll() is not None:
                        break
                    continue
                chunk = os.read(fd, 4096)
                if not chunk:
                    break
                buf += chunk
                if b"\n" in buf or b"\r" in buf:
                    decoded = buf.decode("utf-8", errors="ignore")
                    cleaned = ANSI_RE.sub("", decoded)
                    for line in re.split(r"[\r\n]+", cleaned):
                        s = line.strip()
                        if s:
                            with self._lock:
                                self._tail.append(s[:200])
                    buf = b""
            except OSError:
                break

    def start_voice(
        self,
        speaker: str = "Fola",
        duplex: bool = True,
        force_restart: bool = False,
        continue_last: bool = False,
    ) -> dict[str, Any]:
        agy_bin = find_agy_binary()
        if not agy_bin:
            return {"ok": False, "running": False, "live_ready": False, "message": "未找到 agy CLI，请先安装 ~/.local/bin/agy"}

        with self._lock:
            already = self._proc is not None and self._proc.poll() is None

        # Isolated ANTIGRAVITY_MIC TCP pipe: NEVER touch macOS system speaker/mic!
        routed_note = "（独立专通道，不占用 Mac 扬声器，看视频零串音）"

        if already and self.is_live_ready() and not force_restart:
            return {
                "ok": True,
                "running": True,
                "live_ready": True,
                "message": f"Fola 会话已在运行中，已直接复用当前通话{routed_note}",
            }

        if already:
            self.stop_voice(restore_audio=False)

        master_fd, slave_fd = pty.openpty()
        winsize = struct.pack("HHHH", 40, 120, 0, 0)
        fcntl.ioctl(slave_fd, termios.TIOCSWINSZ, winsize)

        env = os.environ.copy()
        env["TERM"] = "xterm-256color"
        env["PATH"] = f"{Path.home() / '.local/bin'}:/opt/homebrew/bin:/usr/local/bin:{env.get('PATH', '')}"
        env["SSH_CONNECTION"] = "127.0.0.1 12345 127.0.0.1 22"
        env["ANTIGRAVITY_MIC"] = direct_hub.address
        # Go gRPC uses environment proxy settings, not macOS System Settings.
        if not env.get("HTTPS_PROXY") and not env.get("https_proxy"):
            try:
                import urllib.request
                proxy = urllib.request.getproxies().get("https")
                if proxy:
                    env["HTTPS_PROXY"] = proxy
                    env["HTTP_PROXY"] = proxy
                    env["NO_PROXY"] = "127.0.0.1,localhost,::1"
            except Exception:
                logger.exception("Could not read system proxy")

        self._start_ts = time.time()
        self._live_ready = False
        self._status_msg = "正在重启续聊 agy..." if continue_last else "正在启动 agy..."

        cmd = [agy_bin, "--continue"] if continue_last else [agy_bin]
        proc = subprocess.Popen(
            cmd,
            stdin=slave_fd,
            stdout=slave_fd,
            stderr=slave_fd,
            cwd=str(Path.home()),
            env=env,
            preexec_fn=os.setsid,
            close_fds=True,
        )
        os.close(slave_fd)

        with self._lock:
            self._proc = proc
            self._master_fd = master_fd
            self._tail.clear()
            self._reader_thread = threading.Thread(target=self._read_loop, args=(master_fd,), daemon=True)
            self._reader_thread.start()

        def bootstrap() -> None:
            try:
                # Step 1: Wait until the TUI prompt is actually rendered (up to 15s)
                t0 = time.time()
                tui_ready = False
                while time.time() - t0 < 15.0:
                    if proc.poll() is not None:
                        self._status_msg = "agy 意外退出"
                        return
                    txt = self._tail_text()
                    if "for shortcuts" in txt or "Auto mode:" in txt or "esc to dismiss" in txt:
                        tui_ready = True
                        break
                    time.sleep(0.3)

                if not tui_ready:
                    logger.warning("Timed out waiting for agy TUI prompt; proceeding anyway")
                else:
                    time.sleep(0.8)

                # Step 2: Dismiss any startup info banner (e.g. "esc to dismiss")
                if "esc to dismiss" in self._tail_text():
                    logger.info("Dismissing agy startup banner with ESC")
                    self._write_pty("\x1b")
                    time.sleep(0.6)

                # Step 3: Set speaker and duplex via slash commands
                self._status_msg = f"正在配置音色 {speaker}..."
                if speaker:
                    self._write_pty(f"/voice speaker {speaker}\r")
                    time.sleep(0.8)
                if duplex:
                    self._write_pty("/voice duplex on\r")
                    time.sleep(0.8)

                # Step 4: Trigger live voice mode directly via `/voice live`
                self._status_msg = "正在接通 Fola 语音..."
                self._write_pty("/voice live\r")
                time.sleep(0.35)
                self._write_pty("\r")
                logger.info("Sent /voice live to headless agy PTY (pid=%d)", proc.pid)

                # Wait up to 8s for verified voice_session_start
                t1 = time.time()
                while time.time() - t1 < 8.0:
                    if proc.poll() is not None:
                        self._status_msg = "agy 意外退出"
                        return
                    txt = self._tail_text()
                    started, quota_warn = self._check_cli_log_state()
                    if "Started voice chat" in txt or "f6 mute" in txt or started:
                        self._live_ready = True
                        self._status_msg = "Fola 已上线，可以开始说话"
                        logger.info("Verified agy live voice session started (pid=%d)", proc.pid)
                        return
                    time.sleep(0.35)

                # Fallback: retry F6 if slash command didn't trigger
                logger.info("/voice live did not confirm yet; sending F6 fallback")
                self._write_pty("\x1b[17~")

                t2 = time.time()
                while time.time() - t2 < 6.0:
                    if proc.poll() is not None:
                        self._status_msg = "agy 意外退出"
                        return
                    txt = self._tail_text()
                    started, _ = self._check_cli_log_state()
                    if "Started voice chat" in txt or "f6 mute" in txt or started:
                        self._live_ready = True
                        self._status_msg = "Fola 已上线，可以开始说话"
                        logger.info("Verified agy live voice started via F6 fallback (pid=%d)", proc.pid)
                        return
                    time.sleep(0.35)

                self._status_msg = "Fola 启动超时，请点「立即拉起 Fola」重试"
                logger.warning("Timed out waiting for agy voice_session_start")
            except Exception as exc:
                self._status_msg = f"拉起异常: {exc}"
                logger.warning("Bootstrap agy voice failed: %s", exc)

        threading.Thread(target=bootstrap, daemon=True).start()
        return {
            "ok": True,
            "running": True,
            "live_ready": False,
            "message": f"正在拉起官方 Fola 语音（约需 4~6 秒，请看到「Fola 已上线」后开始说话）{routed_note}",
        }

    def stop_voice(self, restore_audio: bool = True) -> dict[str, Any]:
        with self._lock:
            proc = self._proc
            fd = self._master_fd
            self._proc = None
            self._master_fd = None
            self._live_ready = False
            self._status_msg = "待机"

        if fd is not None:
            try:
                os.write(fd, b"/voice stop\r")
                time.sleep(0.3)
            except Exception:
                pass
            try:
                os.close(fd)
            except Exception:
                pass

        if proc is not None and proc.poll() is None:
            try:
                os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
                proc.wait(timeout=3)
            except Exception:
                try:
                    os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
                except Exception:
                    pass

        restored = ""
        if restore_audio:
            if self._prev_output:
                set_system_audio_device(self._prev_output, "output")
                restored += f"输出已恢复 {self._prev_output}"
            if self._prev_input:
                set_system_audio_device(self._prev_input, "input")
                restored += (f"，输入已恢复 {self._prev_input}" if restored else f"输入已恢复 {self._prev_input}")

        msg = "已结束 Fola 语音会话" + (f"（{restored}）" if restored else "")
        return {"ok": True, "running": False, "live_ready": False, "message": msg}


agy_manager = AgyVoiceManager()


def synthesize_chime_f32(kind: str) -> np.ndarray:
    """Generate short, pleasant 24kHz float32 chime waveform for smooth downlink mixing."""
    sr = WIRE_SAMPLE_RATE
    if kind == "wake":
        notes = [(587.33, 0.11), (880.00, 0.18)]  # rising D5 -> A5 ("叮咚")
    elif kind == "sleep":
        notes = [(523.25, 0.11), (392.00, 0.18)]  # falling C5 -> G4 ("嘟咚")
    elif kind == "ptt_on":
        notes = [(740.00, 0.06)]  # crisp click up
    else:
        notes = [(440.00, 0.06)]  # crisp click down

    parts = []
    for freq, dur in notes:
        n = int(sr * dur)
        t = np.arange(n, dtype=np.float32) / sr
        env = np.minimum(1.0, t / 0.012) * np.exp(-t * 8.0)
        sig = (0.32 * env * np.sin(2.0 * np.pi * freq * t)).astype(np.float32)
        parts.append(sig)
    return np.concatenate(parts)


class GateController:
    """Server-side mic gate supporting PTT hold-to-talk + offline pocket wake-word + auto-sleep."""

    def __init__(self, wake_engine: LocalWakeWordEngine) -> None:
        self.wake_engine = wake_engine
        self._lock = threading.Lock()
        self.mode: str = "ptt_wake"  # "ptt_wake" | "ptt_only" | "open"
        self.ptt_held: bool = False
        self.ptt_release_grace_until: float = 0.0
        self.wake_active: bool = False
        self.wake_last_activity: float = 0.0
        self.wake_timeout_sec: float = 15.0
        self.wake_words: list[str] = list(DEFAULT_WAKE_WORDS)
        self.last_heard: str = ""
        self.last_event: str = "闭麦待机（按住说话或说 Hey Google / 嗨谷歌）"
        self._chime_cb: Any = None
        self._ensure_agent_cb: Any = None
        self._last_ensure_ts: float = 0.0
        self._asr_busy = False
        self._recognition_generation = 0
        self._manual_sleep = False

    def _invalidate_recognition_locked(self) -> None:
        self._recognition_generation += 1
        self._asr_busy = False

    def reset_connection(self) -> None:
        """A new WebSocket always starts closed, even if the previous peer vanished mid-PTT."""
        with self._lock:
            self._invalidate_recognition_locked()
            self.ptt_held = False
            self.ptt_release_grace_until = 0.0
            self.wake_active = False
            self._manual_sleep = False
            self.mode = "ptt_wake"
            self.wake_last_activity = 0.0
            self.last_event = "新连接已建立，闭麦待机"

    def set_chime_callback(self, cb: Any) -> None:
        self._chime_cb = cb

    def set_ensure_agent_callback(self, cb: Any) -> None:
        self._ensure_agent_cb = cb

    def _maybe_ensure_agent(self) -> None:
        cb = self._ensure_agent_cb
        if cb is None:
            return
        now = time.time()
        with self._lock:
            if now - self._last_ensure_ts < 12.0:
                return
            self._last_ensure_ts = now
        threading.Thread(target=cb, daemon=True).start()

    def _emit_chime(self, kind: str) -> None:
        cb = self._chime_cb
        if cb is not None:
            try:
                cb(kind)
            except Exception:
                pass

    def configure(
        self,
        mode: str | None = None,
        wake_words: list[str] | None = None,
        wake_timeout_sec: float | None = None,
        sleep_now: bool = False,
    ) -> dict[str, Any]:
        with self._lock:
            if mode in ("ptt_wake", "ptt_only", "open"):
                if mode != self.mode:
                    self._invalidate_recognition_locked()
                    self.mode = mode
                    self.ptt_held = False
                    self.ptt_release_grace_until = 0.0
                    self.wake_active = False
                    self._manual_sleep = False
                    if mode == "ptt_only":
                        self.last_event = "闭麦待机（仅按住说话）"
                    elif mode == "open":
                        self.last_event = "自由通话模式（全程开麦）"
                    else:
                        self.last_event = "闭麦待机（按住说话或说 Hey Google / 嗨谷歌）"
                elif not sleep_now and self._manual_sleep:
                    # An explicit mode save is also the user's request to leave
                    # the temporary manual-sleep override.
                    self._manual_sleep = False
                    self.last_event = "自由通话模式（全程开麦）" if mode == "open" else "闭麦待机"
            if wake_words is not None:
                cleaned = [w.strip() for w in wake_words if w and w.strip()]
                self.wake_words = cleaned or list(DEFAULT_WAKE_WORDS)
                self._invalidate_recognition_locked()
            if wake_timeout_sec is not None:
                self.wake_timeout_sec = max(5.0, min(120.0, float(wake_timeout_sec)))
            if sleep_now:
                self._invalidate_recognition_locked()
                if self.mode == "open":
                    self.mode = "ptt_wake"
                self.wake_active = False
                self.ptt_held = False
                self.ptt_release_grace_until = 0.0
                self._manual_sleep = True
                self.last_event = "已手动回到闭麦待机"
        if sleep_now:
            self._emit_chime("sleep")
        return self.snapshot()

    def set_ptt(self, active: bool, source: str = "ui") -> dict[str, Any]:
        now = time.time()
        play_kind: str | None = None
        with self._lock:
            if active:
                self._invalidate_recognition_locked()
                self._manual_sleep = False
                if not self.ptt_held:
                    play_kind = "ptt_on"
                self.ptt_held = True
                self.ptt_release_grace_until = 0.0
                self.wake_active = False
                self.last_event = f"按住说话中（来源：{source}）"
            else:
                if self.ptt_held:
                    self._invalidate_recognition_locked()
                    play_kind = "ptt_off"
                    self.ptt_held = False
                    # Preserve only the real press/release transition tail.
                    self.ptt_release_grace_until = now + 0.35
                    self.last_event = "松手已闭麦待机"
        if play_kind:
            self._emit_chime(play_kind)
        if active:
            self._maybe_ensure_agent()
        return self.snapshot()

    def toggle_wake_active(self, source: str = "headset") -> dict[str, Any]:
        now = time.time()
        opened = False
        denied = False
        with self._lock:
            if self.mode != "ptt_wake":
                self.last_event = "当前模式不允许手动开麦，请使用按住说话"
                denied = True
            else:
                self._invalidate_recognition_locked()
            if denied:
                chime = None
            elif self.wake_active:
                self.wake_active = False
                self.last_event = f"已闭麦待机（{source}）"
                chime = "sleep"
            else:
                self.wake_active = True
                self._manual_sleep = False
                self.wake_last_activity = now
                self.last_event = f"已开麦对话中（{source}）"
                chime = "wake"
                opened = True
        if chime:
            self._emit_chime(chime)
        if opened:
            self._maybe_ensure_agent()
        return self.snapshot()

    def touch_activity(self) -> None:
        with self._lock:
            if self.wake_active:
                self.wake_last_activity = time.time()

    def check_auto_sleep(self) -> None:
        should_chime = False
        with self._lock:
            if self.mode == "ptt_wake" and self.wake_active and not self.ptt_held:
                if time.time() - self.wake_last_activity >= self.wake_timeout_sec:
                    self.wake_active = False
                    self._invalidate_recognition_locked()
                    self.last_event = f"静默超过 {int(self.wake_timeout_sec)} 秒，已自动闭麦待机"
                    should_chime = True
        if should_chime:
            self._emit_chime("sleep")

    def is_mic_open(self) -> bool:
        now = time.time()
        with self._lock:
            if self.mode == "open":
                return not self._manual_sleep
            if self.ptt_held or now < self.ptt_release_grace_until:
                return True
            if self.mode == "ptt_wake" and self.wake_active:
                return True
            return False

    def handle_utterance_async(self, audio_f32: np.ndarray, sample_rate: int = WIRE_SAMPLE_RATE) -> None:
        with self._lock:
            if self.mode != "ptt_wake" or self.ptt_held or self._asr_busy:
                return
            is_currently_awake = self.wake_active
            targets = list(self.wake_words)
            self._asr_busy = True
            generation = self._recognition_generation

        def _worker() -> None:
            try:
                text = self.wake_engine.transcribe_snippet(audio_f32, src_rate=sample_rate)
                if not text:
                    return
                with self._lock:
                    if generation != self._recognition_generation or self.mode != "ptt_wake" or self.ptt_held:
                        return
                    self.last_heard = text[:60]

                if not is_currently_awake:
                    matched = match_phrase(text, targets, use_aliases=True)
                    if matched:
                        logger.info("Wake word matched (%s) from '%s'", matched, text)
                        with self._lock:
                            if generation != self._recognition_generation or self.mode != "ptt_wake" or self.ptt_held:
                                return
                            self.wake_active = True
                            self._manual_sleep = False
                            self.wake_last_activity = time.time()
                            self.last_event = f"已唤醒（「{matched}」），请继续说话"
                        self._emit_chime("wake")
                        self._maybe_ensure_agent()
                else:
                    sleep_hit = match_phrase(text, SLEEP_WORDS, use_aliases=True)
                    if sleep_hit:
                        logger.info("Sleep word matched (%s) from '%s'", sleep_hit, text)
                        with self._lock:
                            if generation != self._recognition_generation or not self.wake_active:
                                return
                            self.wake_active = False
                            self._invalidate_recognition_locked()
                            self.last_event = f"已休眠闭麦（「{sleep_hit}」）"
                        self._emit_chime("sleep")
            except Exception as exc:
                logger.warning("Wake word ASR error: %s", exc)
            finally:
                with self._lock:
                    if generation == self._recognition_generation:
                        self._asr_busy = False

        threading.Thread(target=_worker, daemon=True).start()

    def snapshot(self) -> dict[str, Any]:
        now = time.time()
        with self._lock:
            mic_open = (
                (self.mode == "open" and not self._manual_sleep)
                or self.ptt_held
                or now < self.ptt_release_grace_until
                or (self.mode == "ptt_wake" and self.wake_active)
            )
            rem = 0
            if self.mode == "ptt_wake" and self.wake_active and not self.ptt_held:
                rem = max(0, int(round(self.wake_timeout_sec - (now - self.wake_last_activity))))
            if self._manual_sleep:
                state = "standby"
            elif self.mode == "open":
                state = "open"
            elif self.ptt_held or now < self.ptt_release_grace_until:
                state = "ptt_held"
            elif self.wake_active:
                state = "wake_active"
            else:
                state = "standby"
            return {
                "mode": self.mode,
                "state": state,
                "mic_open": mic_open,
                "ptt_held": self.ptt_held,
                "wake_active": self.wake_active,
                "wake_remaining_sec": rem,
                "wake_timeout_sec": int(self.wake_timeout_sec),
                "wake_words": list(self.wake_words),
                "wake_engine_ready": self.wake_engine.ready,
                "last_heard": self.last_heard,
                "last_event": self.last_event,
            }


direct_hub = AgyDirectAudioHub(host="127.0.0.1", port=24715)
wake_engine = LocalWakeWordEngine(sample_rate=WIRE_SAMPLE_RATE)
gate_controller = GateController(wake_engine=wake_engine)


class DuplexAudioSession:
    """Bridges one WebSocket client via isolated ANTIGRAVITY_MIC TCP pipe (default, zero crosstalk) or BlackHole."""

    def __init__(
        self,
        loop: asyncio.AbstractEventLoop,
        downlink_queue: asyncio.Queue[bytes],
        capture_device: int | str | None,
        playback_device: int | str | None,
        loopback_test: bool = False,
        gate: GateController | None = None,
        direct_hub_ref: AgyDirectAudioHub | None = None,
        uplink_rate: int = WIRE_SAMPLE_RATE,
    ) -> None:
        self.loop = loop
        self.downlink_queue = downlink_queue
        self.capture_device = capture_device
        self.playback_device = playback_device
        self.loopback_test = loopback_test
        self.gate = gate
        self.direct_hub = direct_hub_ref
        self.uplink_rate = uplink_rate

        self._lock = threading.Lock()
        self._uplink_buf: collections.deque[np.ndarray] = collections.deque()
        self._uplink_samples = 0
        self._max_uplink_samples = 48000
        self._target_trim_samples = 48000 // 8

        self._in_stream: sd.InputStream | None = None
        self._out_stream: sd.OutputStream | None = None
        self._in_rate = 48000
        self._out_rate = 48000
        self._running = False
        self._direct_callback = self._on_direct_downlink

        self.uplink_level = 0.0
        self.uplink_last_active = 0.0
        self.downlink_level = 0.0
        self.downlink_last_active = 0.0
        self.uplink_frames = 0
        self.downlink_frames = 0
        self.playback_name = "回环测试"
        self.capture_name = "回环测试"

        self._chime_lock = threading.Lock()
        self._chime_buf: np.ndarray = np.zeros(0, dtype=np.float32)

        self._utterance_detector = SpeechUtteranceDetector(
            sample_rate=self.uplink_rate,
            on_utterance=self._on_speech_utterance,
        )

    def _on_speech_utterance(self, audio_f32: np.ndarray) -> None:
        if self.gate is not None:
            self.gate.handle_utterance_async(audio_f32, sample_rate=self.uplink_rate)

    def _on_direct_downlink(self, raw_24k: bytes, rms: float) -> None:
        if not self._running:
            return
        self.downlink_level = min(1.0, rms * 4.0)
        if rms >= 0.012:
            self.downlink_last_active = time.monotonic()
        self.downlink_frames += 1
        if self.gate is not None and rms >= 0.012:
            self.gate.touch_activity()
        self.loop.call_soon_threadsafe(self._enqueue_downlink, raw_24k)

    def enqueue_chime(self, kind: str) -> None:
        if not self._running:
            return
        wave = synthesize_chime_f32(kind)
        if self.direct_hub is not None:
            self.direct_hub.enqueue_chime(wave)
            return
        with self._chime_lock:
            self._chime_buf = np.concatenate([self._chime_buf, wave]) if self._chime_buf.size else wave

    def start(self) -> None:
        self._running = True
        if self.loopback_test:
            logger.info("Starting audio session in loopback test mode")
            return

        if self.direct_hub is not None:
            self.playback_name = "Fola 独立麦克风专通道（16kHz）"
            self.capture_name = "Fola 独立语音专通道（24kHz · 零系统串音）"
            self.direct_hub.clear_mic_buffer()
            self.direct_hub.set_downlink_callback(self._direct_callback)
            logger.info("Attached WebSocket session to AgyDirectAudioHub (isolated, zero macOS audio crosstalk)")
            return

        if self.playback_device is not None:
            out_info = sd.query_devices(self.playback_device, kind="output")
            self._out_rate = int(out_info["default_samplerate"]) or 48000
            self._out_channels = min(2, int(out_info["max_output_channels"]) or 1)
            self.playback_name = str(out_info["name"])
            self._max_uplink_samples = int(self._out_rate * 0.35)
            self._target_trim_samples = int(self._out_rate * 0.08)
            block_out = max(128, int(round(self._out_rate * WIRE_FRAME_MS / 1000)))
            self._out_stream = sd.OutputStream(
                device=self.playback_device,
                channels=self._out_channels,
                samplerate=self._out_rate,
                dtype="float32",
                blocksize=block_out,
                latency="low",
                callback=self._playback_callback,
            )
            self._out_stream.start()
            logger.info("Opened playback stream -> %s (%d Hz, %d ch)", self.playback_name, self._out_rate, self._out_channels)

        if self.capture_device is not None:
            in_info = sd.query_devices(self.capture_device, kind="input")
            self._in_rate = int(in_info["default_samplerate"]) or 48000
            self._in_channels = min(2, int(in_info["max_input_channels"]) or 1)
            self.capture_name = str(in_info["name"])
            block_in = max(128, int(round(self._in_rate * WIRE_FRAME_MS / 1000)))
            self._in_stream = sd.InputStream(
                device=self.capture_device,
                channels=self._in_channels,
                samplerate=self._in_rate,
                dtype="float32",
                blocksize=block_in,
                latency="low",
                callback=self._capture_callback,
            )
            self._in_stream.start()
            logger.info("Opened capture stream <- %s (%d Hz, %d ch)", self.capture_name, self._in_rate, self._in_channels)

    def stop(self) -> None:
        self._running = False
        if self.direct_hub is not None:
            self.direct_hub.clear_downlink_callback(self._direct_callback)
        for stream in (self._in_stream, self._out_stream):
            if stream is not None:
                try:
                    stream.stop()
                    stream.close()
                except Exception:
                    pass
        self._in_stream = None
        self._out_stream = None
        with self._lock:
            self._uplink_buf.clear()
            self._uplink_samples = 0

    def push_uplink_pcm16(self, raw: bytes) -> None:
        if not self._running or not raw:
            return
        pcm16 = np.frombuffer(raw, dtype=np.int16)
        if pcm16.size == 0:
            return
        f32 = pcm16.astype(np.float32) / 32768.0
        rms = float(np.sqrt(np.mean(f32 * f32)))
        self.uplink_level = min(1.0, rms * 4.0)
        if rms >= 0.010:
            self.uplink_last_active = time.monotonic()
        self.uplink_frames += 1

        if self.loopback_test:
            # Echo back directly to phone speaker for latency/mic check
            self.downlink_level = self.uplink_level
            self.downlink_frames += 1
            self._enqueue_downlink(raw)
            return

        if self.gate is not None:
            self.gate.check_auto_sleep()
            if self.gate.mode == "ptt_wake":
                # Run offline wake/sleep utterance detector only when not holding PTT
                if not self.gate.ptt_held:
                    self._utterance_detector.feed(f32, rms)
                else:
                    self._utterance_detector.reset()
            if rms >= 0.015 and self.gate.wake_active:
                self.gate.touch_activity()
            if not self.gate.is_mic_open():
                # Gate CLOSED -> output pure silence (Fola hears nothing)
                return

        if self.direct_hub is not None:
            if self.uplink_rate == 16000:
                # Native 16kHz mono Int16 straight from Android -> zero resampling!
                self.direct_hub.push_mic_pcm16_16k(raw)
            else:
                res16 = resample_linear(f32, self.uplink_rate, 16000)
                pcm16_16k = (np.clip(res16, -1.0, 1.0) * 32767.0).astype(np.int16).tobytes()
                self.direct_hub.push_mic_pcm16_16k(pcm16_16k)
            return

        resampled = resample_linear(f32, self.uplink_rate, self._out_rate)
        with self._lock:
            self._uplink_buf.append(resampled)
            self._uplink_samples += resampled.size
            # Prevent jitter buffer bloat under network bursts
            while self._uplink_samples > self._max_uplink_samples and len(self._uplink_buf) > 1:
                dropped = self._uplink_buf.popleft()
                self._uplink_samples -= dropped.size
                if self._uplink_samples <= self._target_trim_samples:
                    break

    def _playback_callback(self, outdata: np.ndarray, frames: int, _time_info: Any, _status: Any) -> None:
        out = np.zeros(frames, dtype=np.float32)
        filled = 0
        with self._lock:
            while filled < frames and self._uplink_buf:
                chunk = self._uplink_buf[0]
                need = frames - filled
                if chunk.size <= need:
                    out[filled : filled + chunk.size] = chunk
                    filled += chunk.size
                    self._uplink_buf.popleft()
                    self._uplink_samples -= chunk.size
                else:
                    out[filled:] = chunk[:need]
                    self._uplink_buf[0] = chunk[need:]
                    self._uplink_samples -= need
                    filled = frames
        for c in range(outdata.shape[1]):
            outdata[:, c] = out

    def _capture_callback(self, indata: np.ndarray, _frames: int, _time_info: Any, _status: Any) -> None:
        if not self._running:
            return
        mono = np.mean(indata, axis=1).astype(np.float32) if indata.shape[1] > 1 else indata[:, 0].copy()
        rms = float(np.sqrt(np.mean(mono * mono)))
        self.downlink_level = min(1.0, rms * 4.0)
        if rms >= 0.012:
            self.downlink_last_active = time.monotonic()
        if self.gate is not None and rms >= 0.012:
            # Keep wake window alive while Fola is replying
            self.gate.touch_activity()
        resampled = resample_linear(mono, self._in_rate, WIRE_SAMPLE_RATE)
        with self._chime_lock:
            if self._chime_buf.size > 0:
                n = min(resampled.size, self._chime_buf.size)
                resampled = resampled.copy()
                resampled[:n] += self._chime_buf[:n]
                self._chime_buf = self._chime_buf[n:]
        clipped = np.clip(resampled, -1.0, 1.0)
        pcm16 = (clipped * 32767.0).astype(np.int16).tobytes()
        self.downlink_frames += 1
        self.loop.call_soon_threadsafe(self._enqueue_downlink, pcm16)

    def _enqueue_downlink(self, payload: bytes) -> None:
        if self.downlink_queue.full():
            try:
                self.downlink_queue.get_nowait()
            except asyncio.QueueEmpty:
                pass
        try:
            self.downlink_queue.put_nowait(payload)
        except asyncio.QueueFull:
            pass


app = FastAPI(title="Fola Voice Bridge")
app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")

active_ws: WebSocket | None = None
active_ws_lock = asyncio.Lock()
action_listener: subprocess.Popen | None = None


@app.on_event("startup")
async def on_startup() -> None:
    global action_listener
    direct_hub.start()
    wake_engine.ensure_loaded_async()

    def _ensure_fola_live() -> None:
        if not agy_manager.is_live_ready():
            logger.info("Auto-relaunching Fola (--continue) on PTT/wake activity")
            agy_manager.start_voice(speaker="Fola", duplex=True, continue_last=True)

    gate_controller.set_ensure_agent_callback(_ensure_fola_live)
    if os.environ.get("FOLA_ENABLE_ADB_ACTION") == "1" and shutil.which("adb"):
        action_listener = subprocess.Popen(
            [sys.executable, str(BASE_DIR / "adb_action_ptt.py")],
            cwd=str(BASE_DIR), start_new_session=True,
        )


@app.on_event("shutdown")
async def on_shutdown() -> None:
    if action_listener is not None and action_listener.poll() is None:
        os.killpg(action_listener.pid, signal.SIGTERM)
        await asyncio.to_thread(action_listener.wait)
    await asyncio.to_thread(agy_manager.stop_voice, False)
    direct_hub.stop()


@app.get("/")
async def index() -> FileResponse:
    return FileResponse(
        STATIC_DIR / "index.html",
        headers={"Cache-Control": "no-store, no-cache, must-revalidate"},
    )


@app.get("/manifest.webmanifest")
async def webmanifest() -> FileResponse:
    return FileResponse(
        STATIC_DIR / "manifest.webmanifest",
        media_type="application/manifest+json",
        headers={"Cache-Control": "no-cache"},
    )


@app.get("/sw.js")
async def service_worker() -> FileResponse:
    return FileResponse(
        STATIC_DIR / "sw.js",
        media_type="application/javascript",
        headers={"Cache-Control": "no-cache"},
    )


@app.get("/apple-touch-icon.png")
async def apple_touch_icon() -> FileResponse:
    return FileResponse(
        STATIC_DIR / "apple-touch-icon.png",
        media_type="image/png",
        headers={"Cache-Control": "public, max-age=86400"},
    )


@app.get("/api/health")
async def health() -> dict[str, Any]:
    return {"ok": True, "ts": int(time.time())}


@app.get("/api/devices")
async def api_devices(
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")
    return JSONResponse(list_audio_devices())


@app.post("/api/system-output")
async def api_system_output(
    payload: dict[str, Any],
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")
    device_name = str(payload.get("device", "")).strip()
    if not device_name:
        raise HTTPException(status_code=400, detail="缺少设备名")
    ok, msg = set_system_output_device(device_name)
    return JSONResponse({"ok": ok, "message": msg, "system_output": get_system_output_device()})


@app.post("/api/voice-agent/start")
async def api_voice_agent_start(
    payload: dict[str, Any] | None = None,
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")
    body = payload or {}
    speaker = str(body.get("speaker", "Fola")).strip() or "Fola"
    duplex = bool(body.get("duplex", True))
    force_restart = bool(body.get("force_restart", False))
    continue_last = bool(body.get("continue_last", False))
    res = await asyncio.to_thread(agy_manager.start_voice, speaker, duplex, force_restart, continue_last)
    return JSONResponse(res)


@app.post("/api/test-tone")
async def api_test_tone(
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")

    direct_hub.enqueue_chime(synthesize_chime_f32("wake"))
    return JSONResponse({"ok": True, "message": "已通过独立零串音通道向手机发送提示音，请注意听是否出声"})


@app.post("/api/voice-agent/stop")
async def api_voice_agent_stop(
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")
    res = await asyncio.to_thread(agy_manager.stop_voice, True)
    return JSONResponse(res)


@app.get("/api/voice-agent/status")
async def api_voice_agent_status(
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")
    return JSONResponse(agy_manager.status_summary())


@app.post("/api/ptt")
async def api_ptt(
    payload: dict[str, Any],
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")
    source = str(payload.get("source", "api")).strip() or "api"
    if payload.get("toggle"):
        snap = gate_controller.toggle_wake_active(source=source)
    else:
        active = bool(payload.get("active", False))
        snap = gate_controller.set_ptt(active=active, source=source)
    return JSONResponse({"ok": True, "gate": snap})


@app.post("/api/gate")
async def api_gate(
    payload: dict[str, Any],
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")
    mode = payload.get("mode")
    wake_words = payload.get("wake_words")
    wake_timeout = payload.get("wake_timeout_sec")
    sleep_now = bool(payload.get("sleep_now", False))
    snap = gate_controller.configure(
        mode=str(mode) if mode else None,
        wake_words=list(wake_words) if isinstance(wake_words, list) else None,
        wake_timeout_sec=float(wake_timeout) if wake_timeout is not None else None,
        sleep_now=sleep_now,
    )
    return JSONResponse({"ok": True, "gate": snap})


@app.get("/api/gate")
async def api_gate_get(
    token: str | None = Query(default=None),
    x_bridge_token: str | None = Header(default=None),
) -> JSONResponse:
    if not check_token(token or x_bridge_token):
        raise HTTPException(status_code=401, detail="无效访问令牌")
    return JSONResponse({"ok": True, "gate": gate_controller.snapshot()})


@app.websocket("/ws")
async def ws_bridge(websocket: WebSocket) -> None:
    global active_ws
    token = websocket.query_params.get("token")
    if not check_token(token):
        await websocket.close(code=4401, reason="Unauthorized")
        return

    await websocket.accept()

    async with active_ws_lock:
        if active_ws is not None and active_ws is not websocket:
            if (active_ws.query_params.get("client") == "android"
                    and websocket.query_params.get("client") != "android"):
                await websocket.close(code=4000, reason="Android app is active")
                return
            try:
                await active_ws.close(code=4000, reason="Replaced by newer session")
            except Exception:
                pass
        active_ws = websocket
        gate_controller.reset_connection()
        direct_hub.clear_mic_buffer()

    mode = websocket.query_params.get("mode", "auto")
    capture_param = websocket.query_params.get("capture")
    playback_param = websocket.query_params.get("playback")
    in_rate_param = websocket.query_params.get("in_rate", "")
    uplink_rate = 16000 if in_rate_param == "16000" else WIRE_SAMPLE_RATE

    loopback_test = mode == "loopback"
    use_blackhole = mode == "blackhole"
    use_direct = not loopback_test and not use_blackhole
    capture_dev: int | str | None = None
    playback_dev: int | str | None = None

    if use_blackhole:
        if capture_param and capture_param.isdigit():
            capture_dev = int(capture_param)
        elif capture_param:
            found = find_device_by_name(capture_param, is_input=True)
            capture_dev = found["index"] if found else None
        else:
            found = find_device_by_name("BlackHole 16ch", is_input=True)
            capture_dev = found["index"] if found else None

        if playback_param and playback_param.isdigit():
            playback_dev = int(playback_param)
        elif playback_param:
            found = find_device_by_name(playback_param, is_input=False)
            playback_dev = found["index"] if found else None
        else:
            found = find_device_by_name("BlackHole 2ch", is_input=False)
            playback_dev = found["index"] if found else None

        if capture_dev is None or playback_dev is None:
            await websocket.send_text(
                json.dumps(
                    {
                        "type": "error",
                        "message": "未检测到 BlackHole 2ch / BlackHole 16ch 虚拟声卡。",
                    },
                    ensure_ascii=False,
                )
            )
            await websocket.close(code=4404)
            return

    downlink_queue: asyncio.Queue[bytes] = asyncio.Queue(maxsize=60)
    session = DuplexAudioSession(
        loop=asyncio.get_running_loop(),
        downlink_queue=downlink_queue,
        capture_device=capture_dev,
        playback_device=playback_dev,
        loopback_test=loopback_test,
        gate=None if loopback_test else gate_controller,
        direct_hub_ref=direct_hub if use_direct else None,
        uplink_rate=uplink_rate,
    )
    if not loopback_test:
        gate_controller.set_chime_callback(session.enqueue_chime)

    try:
        session.start()
    except Exception as exc:
        logger.exception("Failed to start audio session")
        await websocket.send_text(
            json.dumps({"type": "error", "message": f"打开 Mac 音频设备失败: {exc}"}, ensure_ascii=False)
        )
        await websocket.close(code=4500)
        return

    await websocket.send_text(
        json.dumps(
            {
                "type": "ready",
                "sample_rate": uplink_rate if loopback_test else WIRE_SAMPLE_RATE,
                "frame_samples": (uplink_rate * 60 // 1000) if loopback_test and uplink_rate == 16000 else WIRE_FRAME_SAMPLES,
                "loopback_test": loopback_test,
                "playback_device": session.playback_name,
                "capture_device": session.capture_name,
            },
            ensure_ascii=False,
        )
    )

    async def sender_task() -> None:
        while True:
            payload = await downlink_queue.get()
            await websocket.send_bytes(payload)

    async def meter_task() -> None:
        tick = 0
        cached_st: dict[str, Any] = {"running": False, "live_ready": False, "status_msg": "待机", "quota_warning": None}
        while True:
            await asyncio.sleep(0.25)
            gate_controller.check_auto_sleep()
            now_mono = time.monotonic()
            if now_mono - session.uplink_last_active > 0.4:
                session.uplink_level = 0.0
            if now_mono - session.downlink_last_active > 0.4:
                session.downlink_level = 0.0
            tick += 1
            if tick % 4 == 1:
                cached_st = agy_manager.status_summary()
            await websocket.send_text(
                json.dumps(
                    {
                        "type": "levels",
                        "uplink": round(session.uplink_level, 3),
                        "downlink": round(session.downlink_level, 3),
                        "uplink_frames": session.uplink_frames,
                        "downlink_frames": session.downlink_frames,
                        "live_ready": cached_st["live_ready"],
                        "agent_status": cached_st["status_msg"],
                        "quota_warning": cached_st.get("quota_warning"),
                        "gate": gate_controller.snapshot(),
                    },
                    ensure_ascii=False,
                )
            )

    send_fut = asyncio.create_task(sender_task())
    meter_fut = asyncio.create_task(meter_task())

    close_reason = "normal"
    try:
        while True:
            msg = await websocket.receive()
            if msg["type"] == "websocket.disconnect":
                close_reason = f"client_disconnect(code={msg.get('code')})"
                break
            if msg.get("bytes"):
                session.push_uplink_pcm16(msg["bytes"])
            elif msg.get("text"):
                try:
                    data = json.loads(msg["text"])
                    mtype = data.get("type")
                    if mtype == "ping":
                        await websocket.send_text(json.dumps({"type": "pong", "t": data.get("t")}))
                    elif mtype == "ptt":
                        snap = gate_controller.set_ptt(bool(data.get("active", False)), source=str(data.get("source", "phone")))
                        await websocket.send_text(json.dumps({"type": "gate", "gate": snap}, ensure_ascii=False))
                    elif mtype == "toggle_wake":
                        snap = gate_controller.toggle_wake_active(source=str(data.get("source", "headset")))
                        await websocket.send_text(json.dumps({"type": "gate", "gate": snap}, ensure_ascii=False))
                    elif mtype == "gate_config":
                        snap = gate_controller.configure(
                            mode=data.get("mode"),
                            wake_words=data.get("wake_words"),
                            wake_timeout_sec=data.get("wake_timeout_sec"),
                            sleep_now=bool(data.get("sleep_now", False)),
                        )
                        await websocket.send_text(json.dumps({"type": "gate", "gate": snap}, ensure_ascii=False))
                except Exception:
                    pass
    except WebSocketDisconnect as exc:
        close_reason = f"ws_disconnect(code={exc.code})"
    except Exception as exc:
        close_reason = f"error({exc})"
        logger.warning("WS loop ended: %s", exc)
    finally:
        send_fut.cancel()
        meter_fut.cancel()
        session.stop()
        async with active_ws_lock:
            if active_ws is websocket:
                gate_controller.set_chime_callback(None)
                gate_controller.reset_connection()
                direct_hub.clear_mic_buffer()
                active_ws = None
        logger.info("Audio bridge session closed: %s", close_reason)
