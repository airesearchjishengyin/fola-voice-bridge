import socket
import struct
import threading
import time
import unittest

from direct_audio_hub import AgyDirectAudioHub


class SpeakerProtocolTests(unittest.TestCase):
    def test_fragmented_hello_and_frames(self):
        hub = AgyDirectAudioHub()
        received = []
        hub.set_downlink_callback(lambda raw, rms: received.append(raw))
        server, client = socket.socketpair()
        worker = threading.Thread(target=hub._serve_speaker, args=(server, b'JETSKI-'))
        worker.start()
        client.settimeout(2)
        client.sendall(b'AUDIO/1 speaker rate=24000\n')
        self.assertEqual(client.recv(100), b'\nJETSKI-AUDIO/1 OK\n')
        pcm = struct.pack('<hhhh', 100, -100, 200, -200)
        frame = b'A' + struct.pack('<I', len(pcm)) + pcm
        for byte in frame:
            client.sendall(bytes([byte]))
        client.sendall(b'C\x00\x00\x00\x00')
        client.shutdown(socket.SHUT_WR)
        worker.join(2)
        client.close()
        self.assertFalse(worker.is_alive())
        self.assertEqual(received, [pcm, b''])

    def test_old_session_cannot_clear_new_callback(self):
        hub = AgyDirectAudioHub()
        first = lambda *_: None
        second = lambda *_: None
        hub.set_downlink_callback(first)
        hub.set_downlink_callback(second)
        hub.clear_downlink_callback(first)
        self.assertIs(hub._downlink_cb, second)
        hub.clear_downlink_callback(second)
        self.assertIsNone(hub._downlink_cb)

    def test_clear_mic_buffer_discards_queued_and_partial_audio(self):
        hub = AgyDirectAudioHub()
        marker = struct.pack('<h', 12345) * 960
        hub.push_mic_pcm16_16k(marker)
        hub.clear_mic_buffer()
        self.assertEqual(hub._mic_queued_bytes, 0)
        self.assertFalse(hub._mic_queue)


if __name__ == '__main__':
    unittest.main()
