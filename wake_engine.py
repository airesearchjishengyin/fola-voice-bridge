import logging
import re
import threading
import time
from typing import Callable

import numpy as np

logger = logging.getLogger("fola-bridge.wake")

DEFAULT_WAKE_WORDS = [
    "hey google",
    "ok google",
    "嗨谷歌",
    "嘿谷歌",
    "你好谷歌",
    "打开语音",
    "fola",
]

# Common fuzzy ASR spellings for "Hey Google" / "嗨谷歌" / "Fola"
BUILTIN_ALIASES = {
    "hey google": ["heygoogle", "heygug", "heigoogle", "okgoogle", "heygo", "黑谷歌", "嗨谷歌", "嘿谷歌", "嘿古哥", "嗨古哥", "黑古哥", "你好谷歌", "海谷歌", "heygu"],
    "嗨谷歌": ["嗨谷歌", "嘿谷歌", "黑谷歌", "海谷歌", "嗨古哥", "嘿古哥", "害谷歌", "heygoogle", "okgoogle"],
    "fola": ["fola", "flora", "fora", "pola", "佛拉", "福拉", "弗拉", "法拉"],
}

SLEEP_WORDS = ["休眠", "闭麦", "进入静音", "停止监听", "结束对话", "go to sleep", "mute mic"]

CLEAN_RE = re.compile(r"[\s\W_]+", re.UNICODE)


def normalize_text(text: str) -> str:
    return CLEAN_RE.sub("", text.lower())


def match_phrase(transcript: str, targets: list[str], use_aliases: bool = True) -> str | None:
    norm = normalize_text(transcript)
    if not norm:
        return None
    for raw in targets:
        key = raw.strip().lower()
        if not key:
            continue
        norm_key = normalize_text(key)
        if norm_key and norm_key in norm:
            return raw.strip()
        if use_aliases and key in BUILTIN_ALIASES:
            for alias in BUILTIN_ALIASES[key]:
                if alias in norm:
                    return raw.strip()
    return None


class LocalWakeWordEngine:
    """Offline wake-word & sleep-word recognizer powered by locally cached faster-whisper-base."""

    def __init__(self, sample_rate: int = 24000) -> None:
        self.sample_rate = sample_rate
        self._model = None
        self._model_lock = threading.Lock()
        self._load_error: str | None = None
        self._ready = False
        self._loading = False

    def ensure_loaded_async(self) -> None:
        with self._model_lock:
            if self._ready or self._loading:
                return
            self._loading = True
        threading.Thread(target=self._load_sync, daemon=True).start()

    def _load_sync(self) -> None:
        t0 = time.time()
        try:
            from faster_whisper import WhisperModel

            model = WhisperModel(
                "base",
                device="cpu",
                compute_type="int8",
                local_files_only=True,
            )
            with self._model_lock:
                self._model = model
                self._ready = True
                self._loading = False
                self._load_error = None
            logger.info("Offline faster-whisper-base loaded in %.2fs", time.time() - t0)
        except Exception as exc:
            with self._model_lock:
                self._loading = False
                self._load_error = str(exc)
            logger.warning("Failed to load local faster-whisper-base: %s", exc)

    @property
    def ready(self) -> bool:
        return self._ready

    @property
    def load_error(self) -> str | None:
        return self._load_error

    def transcribe_snippet(self, pcm_f32: np.ndarray, src_rate: int | None = None) -> str:
        rate = src_rate or self.sample_rate
        if not self._ready or self._model is None or pcm_f32.size < int(rate * 0.25):
            return ""
        if rate == 16000:
            audio_16k = pcm_f32.astype(np.float32, copy=True)
        else:
            dst_len = max(1, int(round(pcm_f32.size * 16000 / rate)))
            x_old = np.linspace(0.0, 1.0, num=pcm_f32.size, endpoint=False)
            x_new = np.linspace(0.0, 1.0, num=dst_len, endpoint=False)
            audio_16k = np.interp(x_new, x_old, pcm_f32).astype(np.float32)

        # Normalize gentle speech so pocket/headset wake words recognize cleanly
        peak = float(np.max(np.abs(audio_16k)))
        if peak > 0.005:
            audio_16k = np.clip(audio_16k * min(4.0, 0.7 / peak), -1.0, 1.0)

        with self._model_lock:
            model = self._model
            if model is None:
                return ""
            # Fast single-pass auto-detect first, then explicit zh/en fallback only if needed;
            # repetition_penalty + no_repeat_ngram_size eliminate Whisper loop hallucinations ("论论论...")
            def _decode(lang: str | None) -> str:
                segments, _info = model.transcribe(
                    audio_16k,
                    language=lang,
                    beam_size=1,
                    best_of=1,
                    temperature=0.0,
                    vad_filter=False,
                    condition_on_previous_text=False,
                    no_speech_threshold=0.55,
                    compression_ratio_threshold=1.8,
                    log_prob_threshold=-0.85,
                    repetition_penalty=1.25,
                    no_repeat_ngram_size=3,
                )
                return "".join(seg.text for seg in segments).strip()

            def _is_degenerate(s: str) -> bool:
                if not s:
                    return True
                # Reject repetitive single-char loops like "论论论论论论"
                if re.search(r"(.)\1{4,}", s):
                    return True
                return False

            text = _decode(None)
            if _is_degenerate(text):
                text = ""
            if text and match_phrase(text, DEFAULT_WAKE_WORDS + SLEEP_WORDS):
                return text

            for lang in ("zh", "en"):
                cand = _decode(lang)
                if _is_degenerate(cand):
                    continue
                if match_phrase(cand, DEFAULT_WAKE_WORDS + SLEEP_WORDS):
                    return cand
                if not text:
                    text = cand
        return text


class SpeechUtteranceDetector:
    """Lightweight energy VAD that emits short speech snippets (~0.4s-2.4s) to a callback without blocking audio."""

    def __init__(
        self,
        sample_rate: int = 24000,
        rms_threshold: float = 0.014,
        min_speech_sec: float = 0.30,
        max_speech_sec: float = 2.40,
        silence_end_sec: float = 0.50,
        on_utterance: Callable[[np.ndarray], None] | None = None,
    ) -> None:
        self.sample_rate = sample_rate
        self.rms_threshold = rms_threshold
        self.min_samples = int(sample_rate * min_speech_sec)
        self.max_samples = int(sample_rate * max_speech_sec)
        self.silence_end_samples = int(sample_rate * silence_end_sec)
        self.on_utterance = on_utterance

        self._pre_roll: list[np.ndarray] = []
        self._pre_roll_samples = 0
        self._max_pre_roll = int(sample_rate * 0.25)

        self._active = False
        self._chunks: list[np.ndarray] = []
        self._samples = 0
        self._silence_samples = 0

    def reset(self) -> None:
        self._active = False
        self._chunks.clear()
        self._samples = 0
        self._silence_samples = 0

    def feed(self, f32_chunk: np.ndarray, rms: float) -> None:
        if f32_chunk.size == 0:
            return
        if not self._active:
            self._pre_roll.append(f32_chunk)
            self._pre_roll_samples += f32_chunk.size
            while self._pre_roll_samples > self._max_pre_roll and len(self._pre_roll) > 1:
                dropped = self._pre_roll.pop(0)
                self._pre_roll_samples -= dropped.size

            if rms >= self.rms_threshold:
                self._active = True
                self._chunks = list(self._pre_roll)
                self._samples = self._pre_roll_samples
                self._silence_samples = 0
            return

        self._chunks.append(f32_chunk)
        self._samples += f32_chunk.size
        if rms < self.rms_threshold:
            self._silence_samples += f32_chunk.size
        else:
            self._silence_samples = 0

        should_flush = (
            self._silence_samples >= self.silence_end_samples
            or self._samples >= self.max_samples
        )
        if should_flush:
            audio = np.concatenate(self._chunks) if self._chunks else np.zeros(0, dtype=np.float32)
            self.reset()
            if audio.size >= self.min_samples and self.on_utterance is not None:
                self.on_utterance(audio)
