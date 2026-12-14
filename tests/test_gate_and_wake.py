import threading
import time
import unittest

import numpy as np

import server as s
import wake_engine as w


class GateAndWakeRegressionTests(unittest.TestCase):
    def setUp(self) -> None:
        self.gate = s.GateController(s.wake_engine)

    def test_word_boundary_blocks_false_english_wake(self) -> None:
        self.assertIsNone(w.match_phrase("for a minute", w.DEFAULT_WAKE_WORDS))
        self.assertIsNone(w.match_phrase("they got it", w.DEFAULT_WAKE_WORDS))
        self.assertIsNone(w.match_phrase("hello world", w.DEFAULT_WAKE_WORDS))
        self.assertIsNotNone(w.match_phrase("Hey Google", w.DEFAULT_WAKE_WORDS))
        self.assertIsNotNone(w.match_phrase("HeyGoogle", w.DEFAULT_WAKE_WORDS))
        self.assertIsNotNone(w.match_phrase("嗨谷歌", w.DEFAULT_WAKE_WORDS))
        self.assertIsNotNone(w.match_phrase("你好骨哥", w.DEFAULT_WAKE_WORDS))
        self.assertIsNotNone(w.match_phrase("Fola", w.DEFAULT_WAKE_WORDS))

    def test_traditional_and_alias_sleep_words(self) -> None:
        self.assertIsNotNone(w.match_phrase("結束對話", w.SLEEP_WORDS, use_aliases=True))
        self.assertIsNotNone(w.match_phrase("修眠", w.SLEEP_WORDS, use_aliases=True))
        self.assertIsNotNone(w.match_phrase("go to sleep", w.SLEEP_WORDS, use_aliases=True))
        self.assertIsNotNone(w.match_phrase("mute mic", w.SLEEP_WORDS, use_aliases=True))

    def test_reset_connection_clears_ptt_and_wake(self) -> None:
        self.gate.set_ptt(True)
        self.assertTrue(self.gate.is_mic_open())
        self.gate.reset_connection()
        self.assertFalse(self.gate.ptt_held)
        self.assertFalse(self.gate.wake_active)
        self.assertFalse(self.gate.is_mic_open())

    def test_sleep_now_closes_open_mode_and_switches_mode(self) -> None:
        snap = self.gate.configure(mode="open", sleep_now=True)
        self.assertFalse(snap["mic_open"])
        self.assertEqual(snap["state"], "standby")
        self.assertEqual(snap["mode"], "ptt_wake")

    def test_duplicate_ptt_release_stays_closed(self) -> None:
        snap = self.gate.set_ptt(False)
        self.assertFalse(snap["mic_open"])

    def test_toggle_wake_denied_in_ptt_only(self) -> None:
        self.gate.configure(mode="ptt_only")
        snap = self.gate.toggle_wake_active("headset")
        self.assertFalse(snap["mic_open"])
        self.assertEqual(snap["state"], "standby")
        snap2 = self.gate.configure(mode="ptt_wake")
        self.assertFalse(snap2["mic_open"])

    def test_clear_custom_wake_words_resets_defaults(self) -> None:
        self.gate.configure(wake_words=["测试词"])
        snap = self.gate.configure(wake_words=[])
        self.assertEqual(snap["wake_words"], w.DEFAULT_WAKE_WORDS)

    def test_stale_asr_ignored_after_manual_actions(self) -> None:
        for action in ("sleep", "ptt", "mode"):
            started = threading.Event()
            release = threading.Event()

            class FakeEngine:
                ready = True

                def transcribe_snippet(self, *_a, **_kw):
                    started.set()
                    release.wait(2.0)
                    return "嗨谷歌"

            g = s.GateController(FakeEngine())
            g.handle_utterance_async(np.zeros(16000, dtype=np.float32), sample_rate=16000)
            self.assertTrue(started.wait(1.0))
            if action == "sleep":
                g.configure(sleep_now=True)
            elif action == "ptt":
                g.set_ptt(True)
                g.set_ptt(False)
            else:
                g.configure(mode="ptt_only")
                g.configure(mode="ptt_wake")
            release.set()
            time.sleep(0.45)
            self.assertFalse(g.is_mic_open(), f"Stale ASR re-opened mic after {action}")

    def test_vad_ignores_short_noise_and_clears_preroll(self) -> None:
        for rate in (16000, 24000):
            collected: list[np.ndarray] = []
            det = w.SpeechUtteranceDetector(sample_rate=rate, on_utterance=collected.append)
            det.feed(np.full(int(rate * 0.06), 0.1, dtype=np.float32), 0.1)
            det.feed(np.zeros(int(rate * 0.54), dtype=np.float32), 0.0)
            self.assertEqual(len(collected), 0)

            det.feed(np.full(int(rate * 0.36), 0.2, dtype=np.float32), 0.2)
            det.feed(np.zeros(int(rate * 0.54), dtype=np.float32), 0.0)
            self.assertEqual(len(collected), 1)
            self.assertFalse(np.any(collected[0] == np.float32(0.1)))


if __name__ == "__main__":
    unittest.main()
