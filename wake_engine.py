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
    "fola",
    "你好 Fola",
    "嘿 Fola",
    "嗨 Fola",
    "唤醒 Fola",
    "开始 Fola",
    "开始对话",
    "唤醒语音",
    "小助手",
    "你好助手",
    "开始语音",
    "打开语音助手",
]

# Common fuzzy ASR spellings for "Hey Google" / "嗨谷歌" / "Fola"
BUILTIN_ALIASES = {
    # Keep English aliases as complete words. Substring aliases such as "heygo"
    # and "fora" caused ordinary sentences to open the microphone.
    "hey google": ["heygoogle", "黑谷歌", "嗨谷歌", "嘿谷歌", "嘿古哥", "嗨古哥", "黑古哥", "海谷歌"],
    "ok google": ["okgoogle", "欧克谷歌", "哦可谷歌"],
    "嗨谷歌": ["嘿谷歌", "黑谷歌", "海谷歌", "嗨古哥", "嘿古哥", "害谷歌", "你好骨哥"],
    "嘿谷歌": ["黑谷歌", "海谷歌", "嘿古哥", "你好骨哥"],
    "你好谷歌": ["你好骨哥", "你好古哥"],
    "fola": ["佛拉", "福拉", "弗拉", "法拉"],
}

SLEEP_WORDS = [
    "休眠", "闭麦", "关闭麦克风", "停止监听", "停止语音", "结束对话", "结束通话",
    "回到待机", "进入待机", "暂停监听", "静音", "不要监听", "停止收音",
    "go to sleep", "mute mic", "mute microphone", "stop listening", "stop listening now",
]
SLEEP_ALIASES = {
    "休眠": ["修眠", "睡眠"],
    "闭麦": ["闭上麦克风"],
    "静音": ["静音麦克风"],
}

TRADITIONAL_TO_SIMPLIFIED = str.maketrans({
    "結": "结", "束": "束", "對": "对", "話": "话", "語": "语", "進": "进",
    "入": "入", "靜": "静", "聽": "听", "閉": "闭", "麥": "麦", "開": "开",
    "啟": "启", "動": "动", "習": "习", "復": "复", "說": "说", "喚": "唤",
    "關": "关", "監": "监", "暫": "暂", "聲": "声", "個": "个",
})

CLEAN_RE = re.compile(r"[\s\W_]+", re.UNICODE)


def normalize_text(text: str) -> str:
    return CLEAN_RE.sub("", text.lower().translate(TRADITIONAL_TO_SIMPLIFIED))


def _phrase_matches(transcript: str, phrase: str) -> bool:
    """Chinese phrases match within a sentence; English phrases require word boundaries."""
    norm_transcript = normalize_text(transcript)
    norm_phrase = normalize_text(phrase)
    if not norm_phrase:
        return False
    if any("\u3400" <= c <= "\u9fff" for c in norm_phrase):
        return norm_phrase in norm_transcript
    words = re.findall(r"[a-z0-9]+", phrase.lower())
    if not words:
        return False
    pattern = r"(?<![a-z0-9])" + r"[\W_]+".join(map(re.escape, words)) + r"(?![a-z0-9])"
    return re.search(pattern, transcript.lower(), flags=re.IGNORECASE) is not None


def match_phrase(transcript: str, targets: list[str], use_aliases: bool = True) -> str | None:
    norm = normalize_text(transcript)
    if not norm:
        return None
    for raw in targets:
        key = raw.strip().lower()
        if not key:
            continue
        if _phrase_matches(transcript, key):
            return raw.strip()
        aliases = BUILTIN_ALIASES.get(key, [])
        if use_aliases and key in SLEEP_ALIASES:
            aliases = SLEEP_ALIASES[key]
        if use_aliases and aliases:
            for alias in aliases:
                if _phrase_matches(transcript, alias):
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
        self._voiced_samples = 0
        self._silence_samples = 0

    def reset(self) -> None:
        self._active = False
        self._chunks.clear()
        self._samples = 0
        self._voiced_samples = 0
        self._silence_samples = 0
        self._pre_roll.clear()
        self._pre_roll_samples = 0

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
                self._voiced_samples = f32_chunk.size
                self._silence_samples = 0
            return

        self._chunks.append(f32_chunk)
        self._samples += f32_chunk.size
        if rms < self.rms_threshold:
            self._silence_samples += f32_chunk.size
        else:
            self._silence_samples = 0
            self._voiced_samples += f32_chunk.size

        should_flush = (
            self._silence_samples >= self.silence_end_samples
            or self._samples >= self.max_samples
        )
        if should_flush:
            audio = np.concatenate(self._chunks) if self._chunks else np.zeros(0, dtype=np.float32)
            voiced_samples = self._voiced_samples
            self.reset()
            if voiced_samples >= self.min_samples and self.on_utterance is not None:
                self.on_utterance(audio)
