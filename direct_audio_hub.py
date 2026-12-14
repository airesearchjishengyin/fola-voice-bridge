import collections
import logging
import socket
import struct
import threading
import time
from typing import Callable

import numpy as np

logger = logging.getLogger("fola-bridge.direct-audio")

MIC_RATE = 16000
MIC_FRAME_MS = 20
MIC_FRAME_SAMPLES = MIC_RATE * MIC_FRAME_MS // 1000  # 320 samples (640 bytes)

SPEAKER_RATE = 24000
SPEAKER_FRAME_SAMPLES = 480  # 20ms @ 24kHz (960 bytes)
SPEAKER_WS_CHUNK_SAMPLES = 1440  # 60ms @ 24kHz (2880 bytes, 16.6 fps over WAN)


class AgyDirectAudioHub:
    """Implements the documented ANTIGRAVITY_MIC loopback protocol directly in Python.

    Completely isolates `agy` CLI voice audio from macOS system speakers and microphones:
    - Mac speakers stay on MacBook Air扬声器 (zero video/music/system-sound crosstalk to phone)
    - Uplink (Phone -> agy): streams gated 16kHz mono Int16 PCM on the MIC TCP socket
    - Downlink (agy -> Phone): receives Fola's 24kHz mono Int16 PCM on the SPEAKER TCP socket
    """

    def __init__(self, host: str = "127.0.0.1", port: int = 24715) -> None:
        self.host = host
        self.port = port
        self._srv: socket.socket | None = None
        self._stop = threading.Event()

        self._mic_lock = threading.Lock()
        self._mic_queue: collections.deque[bytes] = collections.deque()
        self._mic_queued_bytes = 0
        self._mic_generation = 0
        self._max_mic_bytes = MIC_RATE * 2 * 2  # allow 2.0s WAN burst without chopping syllables
        self._mic_connected = False

        self._spk_connected = False
        self._downlink_cb: Callable[[bytes, float], None] | None = None
        self._chime_lock = threading.Lock()
        self._chime_buf: np.ndarray = np.zeros(0, dtype=np.float32)

    @property
    def address(self) -> str:
        return f"{self.host}:{self.port}"

    @property
    def mic_connected(self) -> bool:
        return self._mic_connected

    @property
    def speaker_connected(self) -> bool:
        return self._spk_connected

    def set_downlink_callback(self, cb: Callable[[bytes, float], None] | None) -> None:
        self._downlink_cb = cb

    def clear_downlink_callback(self, cb: Callable[[bytes, float], None]) -> None:
        # An older WebSocket must never clear its replacement's callback.
        if self._downlink_cb == cb:
            self._downlink_cb = None
            self.clear_mic_buffer()

    def enqueue_chime(self, wave_f32_24k: np.ndarray) -> None:
        with self._chime_lock:
            self._chime_buf = np.concatenate([self._chime_buf, wave_f32_24k]) if self._chime_buf.size else wave_f32_24k.copy()

    def push_mic_pcm16_16k(self, pcm16_bytes: bytes) -> None:
        if not pcm16_bytes:
            return
        with self._mic_lock:
            self._mic_queue.append(pcm16_bytes)
            self._mic_queued_bytes += len(pcm16_bytes)
            while self._mic_queued_bytes > self._max_mic_bytes and len(self._mic_queue) > 1:
                dropped = self._mic_queue.popleft()
                self._mic_queued_bytes -= len(dropped)

    def clear_mic_buffer(self) -> None:
        with self._mic_lock:
            self._mic_queue.clear()
            self._mic_queued_bytes = 0
            self._mic_generation += 1

    def start(self) -> None:
        if self._srv is not None:
            return
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.host, self.port))
        srv.listen(8)
        srv.settimeout(0.5)
        self._srv = srv
        self._stop.clear()
        threading.Thread(target=self._accept_loop, daemon=True, name="agy-direct-accept").start()
        threading.Thread(target=self._chime_pump_loop, daemon=True, name="agy-direct-chime").start()
        logger.info("AgyDirectAudioHub listening on %s (process-isolated, zero macOS audio crosstalk)", self.address)

    def stop(self) -> None:
        self._stop.set()
        if self._srv is not None:
            try:
                self._srv.close()
            except Exception:
                pass
            self._srv = None

    def _accept_loop(self) -> None:
        while not self._stop.is_set() and self._srv is not None:
            try:
                conn, addr = self._srv.accept()
                threading.Thread(target=self._handle_conn, args=(conn, addr), daemon=True).start()
            except socket.timeout:
                continue
            except OSError:
                break

    def _chime_pump_loop(self) -> None:
        """Plays queued chimes even when Fola is currently silent (no active speaker bytes)."""
        while not self._stop.is_set():
            chunk_f32: np.ndarray | None = None
            with self._chime_lock:
                if self._chime_buf.size > 0:
                    n = min(SPEAKER_FRAME_SAMPLES, self._chime_buf.size)
                    out = np.zeros(SPEAKER_FRAME_SAMPLES, dtype=np.float32)
                    out[:n] = self._chime_buf[:n]
                    self._chime_buf = self._chime_buf[n:]
                    chunk_f32 = out
            if chunk_f32 is not None:
                cb = self._downlink_cb
                if cb is not None:
                    pcm16 = (np.clip(chunk_f32, -1.0, 1.0) * 32767.0).astype(np.int16).tobytes()
                    rms = float(np.sqrt(np.mean(chunk_f32 * chunk_f32)))
                    cb(pcm16, rms)
                time.sleep(0.019)
            else:
                time.sleep(0.03)

    def _handle_conn(self, conn: socket.socket, addr: tuple[str, int]) -> None:
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        conn.settimeout(0.18)
        first = b""
        try:
            first = conn.recv(256)
            while first and b"JETSKI-AUDIO/".startswith(first):
                more = conn.recv(256)
                if not more:
                    break
                first += more
        except socket.timeout:
            pass
        except OSError:
            conn.close()
            return

        if first.startswith(b"JETSKI-AUDIO/"):
            self._serve_speaker(conn, first)
        else:
            self._serve_mic(conn)

    def _serve_mic(self, conn: socket.socket) -> None:
        self._mic_connected = True
        logger.info("agy MIC stream connected (isolated 16kHz PCM)")
        silence_frame = b"\x00" * (MIC_FRAME_SAMPLES * 2)
        pending = bytearray()
        next_tick = time.perf_counter()
        generation = self._mic_generation
        try:
            while not self._stop.is_set():
                with self._mic_lock:
                    if generation != self._mic_generation:
                        generation = self._mic_generation
                        pending.clear()
                    while self._mic_queue and len(pending) < len(silence_frame) * 2:
                        chunk = self._mic_queue.popleft()
                        self._mic_queued_bytes -= len(chunk)
                        pending.extend(chunk)

                if len(pending) >= len(silence_frame):
                    out = bytes(pending[: len(silence_frame)])
                    del pending[: len(silence_frame)]
                else:
                    out = silence_frame

                conn.sendall(out)
                next_tick += MIC_FRAME_MS / 1000.0
                sleep_for = next_tick - time.perf_counter()
                if sleep_for > 0:
                    time.sleep(sleep_for)
                else:
                    next_tick = time.perf_counter()
        except OSError:
            pass
        finally:
            self._mic_connected = False
            try:
                conn.close()
            except Exception:
                pass
            logger.info("agy MIC stream disconnected")

    def _serve_speaker(self, conn: socket.socket, first: bytes) -> None:
        # The official player sends A/C frames, each with a five-byte header.
        # TCP reads may split any part of the hello, header, or PCM payload.
        buf = bytearray(first)
        conn.settimeout(0.5)
        try:
            while b"\n" not in buf:
                data = conn.recv(256)
                if not data:
                    return
                buf.extend(data)
                if len(buf) > 4096:
                    raise ValueError("Speaker hello too long")
            header, _, extra = buf.partition(b"\n")
            if header != b"JETSKI-AUDIO/1 speaker rate=24000":
                raise ValueError("Unsupported speaker hello")
            logger.info("agy SPEAKER stream connected (%s)", header.decode())
            conn.sendall(b"\nJETSKI-AUDIO/1 OK\n")
            self._spk_connected = True
            buf = bytearray(extra)
            while not self._stop.is_set():
                while len(buf) >= 5:
                    tag, length = struct.unpack_from("<BI", buf)
                    if length > 1024 * 1024:
                        raise ValueError("Speaker frame exceeds 1 MiB")
                    if len(buf) < 5 + length:
                        break
                    payload = bytes(buf[5:5 + length])
                    del buf[:5 + length]
                    if tag == ord("C"):
                        cb = self._downlink_cb
                        if cb is not None:
                            cb(b"", 0.0)
                    elif tag == ord("A"):
                        if len(payload) % 2:
                            raise ValueError("Unaligned PCM payload")
                        # Pack into 60ms PCM chunks (16.6 fps) for smooth low-overhead WAN delivery
                        for offset in range(0, len(payload), SPEAKER_WS_CHUNK_SAMPLES * 2):
                            raw = payload[offset:offset + SPEAKER_WS_CHUNK_SAMPLES * 2]
                            if raw:
                                arr = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
                                cb = self._downlink_cb
                                if cb is not None:
                                    cb(raw, float(np.sqrt(np.mean(arr * arr))))
                    else:
                        raise ValueError("Unknown speaker frame type")
                try:
                    data = conn.recv(65536)
                    if not data:
                        break
                    buf.extend(data)
                except socket.timeout:
                    continue
        except (OSError, ValueError) as exc:
            logger.info("Speaker stream ended: %s", exc)
        finally:
            self._spk_connected = False
            conn.close()
            logger.info("agy SPEAKER stream disconnected")
