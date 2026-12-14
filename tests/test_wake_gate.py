import threading
import time
import unittest

import numpy as np

import server
from wake_engine import (
    DEFAULT_WAKE_WORDS,
    SLEEP_WORDS,
    SpeechUtteranceDetector,
    match_phrase,
)


class FakeWakeEngine:
    ready = True

    def __init__(self, result=""):
        self.result = result
        self.started = threading.Event()
        self.release = threading.Event()
        self.block = False

    def transcribe_snippet(self, *_args, **_kwargs):
        self.started.set()
        if self.block:
            self.release.wait(2)
        return self.result


class GateRegressionTests(unittest.TestCase):
    def setUp(self):
        self.engine = FakeWakeEngine("嗨谷歌")
        self.gate = server.GateController(self.engine)

    def wait_asr(self):
        deadline = time.time() + 2
        while self.gate._asr_busy and time.time() < deadline:
            time.sleep(.01)

    def test_new_connection_resets_open_ptt_wake_and_grace(self):
        self.gate.set_ptt(True)
        self.gate.reset_connection()
        self.assertFalse(self.gate.snapshot()["mic_open"])
        self.gate.toggle_wake_active()
        self.gate.reset_connection()
        self.assertFalse(self.gate.snapshot()["mic_open"])
        self.assertEqual(self.gate.mode, "ptt_wake")

    def test_duplicate_release_does_not_open_mic(self):
        self.gate.set_ptt(False)
        self.assertFalse(self.gate.snapshot()["mic_open"])
        self.gate.set_ptt(True)
        self.gate.set_ptt(False)
        self.assertTrue(self.gate.snapshot()["mic_open"])
        time.sleep(.36)
        self.assertFalse(self.gate.snapshot()["mic_open"])

    def test_manual_sleep_overrides_open_mode(self):
        self.gate.configure(mode="open")
        self.assertTrue(self.gate.is_mic_open())
        result = self.gate.configure(sleep_now=True)
        self.assertFalse(result["mic_open"])
        self.assertFalse(self.gate.is_mic_open())
        self.assertTrue(self.gate.configure(mode="open")["mic_open"])

    def test_toggle_wake_rejected_in_ptt_only_mode(self):
        result = self.gate.configure(mode="ptt_only")
        self.assertFalse(result["mic_open"])
        result = self.gate.toggle_wake_active()
        self.assertFalse(result["mic_open"])
        self.assertFalse(result["wake_active"])

    def test_auto_sleep_can_be_checked_without_audio_frames(self):
        self.gate.toggle_wake_active()
        self.gate.wake_last_activity -= 16
        self.gate.check_auto_sleep()
        self.assertFalse(self.gate.snapshot()["mic_open"])

    def test_stale_asr_cannot_reopen_after_manual_sleep(self):
        self.engine.block = True
        self.gate.handle_utterance_async(np.ones(16000, dtype=np.float32), 16000)
        self.assertTrue(self.engine.started.wait(1))
        self.gate.configure(sleep_now=True)
        self.engine.release.set()
        self.wait_asr()
        self.assertFalse(self.gate.snapshot()["mic_open"])

    def test_stale_asr_cannot_reopen_after_ptt_cycle(self):
        self.engine.block = True
        self.gate.handle_utterance_async(np.ones(16000, dtype=np.float32), 16000)
        self.assertTrue(self.engine.started.wait(1))
        self.gate.set_ptt(True)
        self.gate.set_ptt(False)
        self.engine.release.set()
        self.wait_asr()
        time.sleep(.02)
        self.assertFalse(self.gate.wake_active)

    def test_empty_wake_list_restores_defaults(self):
        self.gate.configure(wake_words=["自定义词"])
        result = self.gate.configure(wake_words=[])
        self.assertEqual(result["wake_words"], DEFAULT_WAKE_WORDS)


class WakePhraseTests(unittest.TestCase):
    def test_english_matches_require_word_boundaries(self):
        self.assertIsNone(match_phrase("for a minute", DEFAULT_WAKE_WORDS))
        self.assertIsNone(match_phrase("they got it", DEFAULT_WAKE_WORDS))
        self.assertIsNone(match_phrase("hello world", DEFAULT_WAKE_WORDS))
        self.assertEqual(match_phrase("Well, Hey Google!", DEFAULT_WAKE_WORDS), "hey google")

    def test_expanded_wake_phrases(self):
        phrases = ["你好 Fola", "开始对话", "唤醒语音", "小助手", "你好助手", "开始语音", "打开语音助手"]
        for phrase in phrases:
            with self.subTest(phrase=phrase):
                self.assertIsNotNone(match_phrase("请" + phrase + "。", DEFAULT_WAKE_WORDS))

    def test_sleep_phrases_handle_traditional_and_asr_variants(self):
        for phrase in ["闭麦", "关闭麦克风", "结束对话", "Go to sleep", "mute microphone", "結束對話", "修眠"]:
            with self.subTest(phrase=phrase):
                self.assertIsNotNone(match_phrase(phrase, SLEEP_WORDS, use_aliases=True))

    def test_empty_custom_wake_phrase_never_matches(self):
        self.assertIsNone(match_phrase("for a minute", ["fola"]))


class UtteranceDetectorTests(unittest.TestCase):
    def run_detector(self, sample_rate, voiced_seconds):
        emitted = []
        detector = SpeechUtteranceDetector(sample_rate=sample_rate, on_utterance=emitted.append)
        frame = int(sample_rate * .06)
        for _ in range(round(voiced_seconds / .06)):
            detector.feed(np.full(frame, .2, np.float32), .2)
        for _ in range(9):
            detector.feed(np.zeros(frame, np.float32), 0.0)
        return emitted

    def test_short_noise_below_minimum_is_discarded(self):
        for rate in (16000, 24000):
            with self.subTest(rate=rate):
                self.assertEqual(self.run_detector(rate, .06), [])

    def test_valid_speech_is_emitted(self):
        for rate in (16000, 24000):
            with self.subTest(rate=rate):
                utterances = self.run_detector(rate, .36)
                self.assertEqual(len(utterances), 1)
                self.assertGreater(utterances[0].size, 0)

    def test_preroll_is_cleared_after_short_noise(self):
        rate = 16000
        frame = round(rate * .06)
        emitted = []
        detector = SpeechUtteranceDetector(sample_rate=rate, on_utterance=emitted.append)
        detector.feed(np.full(frame, .1, np.float32), .1)
        for _ in range(9):
            detector.feed(np.zeros(frame, np.float32), 0.0)
        for _ in range(6):
            detector.feed(np.full(frame, .2, np.float32), .2)
        for _ in range(9):
            detector.feed(np.zeros(frame, np.float32), 0.0)
        self.assertEqual(len(emitted), 1)
        self.assertFalse(np.any(np.isclose(emitted[0], .1)))


if __name__ == "__main__":
    unittest.main()
