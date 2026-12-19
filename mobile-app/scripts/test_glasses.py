import io
import json
import shutil
import socket
import struct
import sys
import tempfile
import threading
import time
import unittest
import wave
from pathlib import Path
from unittest.mock import patch

import blens
import glasses

TOKEN = 'a' * 32
READY = b'BLENS/1 READY ' + TOKEN.encode() + b'\n'
VECTORS = Path(__file__).resolve().parent.parent / 'protocol' / 'vectors.json'
# Endless silence, paced like a microphone (100 ms blocks), until terminated.
ENDLESS_MIC = [sys.executable, '-c',
               'import sys, time\n'
               'while True:\n'
               '    sys.stdout.buffer.write(bytes(3200)); sys.stdout.buffer.flush(); time.sleep(0.02)']


class FakePhone:
    """The phone end of the forwarded socket, speaking blens/1 like AdbGlassesSource."""

    def __init__(self, sock):
        self.sock = sock
        self.reader = sock.makefile('rb')

    def control(self, body):
        self.sock.sendall(blens.stream_message(blens.CH_CONTROL, body))

    def greeting(self):
        line = self.reader.readline()
        channel, body = blens.read_stream_message(self.reader)
        return line, channel, json.loads(body)

    def message(self):
        return blens.read_stream_message(self.reader)

    def rest(self):
        messages = []
        while (message := self.message()) is not None:
            messages.append(message)
        return messages


def events(messages):
    return [json.loads(body) for channel, body in messages if channel == blens.CH_EVENT]


def audio(messages):
    return [body for channel, body in messages if channel == blens.CH_AUDIO]


def run_in_thread(target, *args):
    box = {}

    def run():
        try:
            box['result'] = target(*args)
        except BaseException as exc:  # noqa: BLE001 - surfaced to the test
            box['error'] = exc
    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    return thread, box


class ProtocolBytesTest(unittest.TestCase):
    def test_reference_reproduces_committed_vectors(self):
        self.assertEqual(json.loads(VECTORS.read_text()), json.loads(json.dumps(blens.vectors())))

    def test_usb_messages_match_vectors(self):
        vectors = {v['name']: v['hex'] for v in blens.vectors()['streamMessages']}
        start = blens.stream_message(blens.CH_CONTROL, blens.start_command(7, blens.CODEC_PCM16))
        started = blens.stream_message(blens.CH_EVENT, blens.json_bytes(
            glasses.started_event(7, blens.CODEC_PCM16, 'mic')))
        self.assertEqual(start.hex(), vectors['control start over USB'])
        self.assertEqual(started.hex(), vectors['event started over USB'])

    def test_audio_packet_from_raw_bytes_matches_reference(self):
        samples = [-32768, -1, 0, 1, 1000, 32767]
        raw = struct.pack('<6h', *samples)
        for codec in (blens.CODEC_PCM16, blens.CODEC_MULAW):
            self.assertEqual(glasses.audio_packet(codec, 9, 70000, raw),
                             blens.audio_packet(codec, 9, 70000, samples))

    def test_info_is_blens_1(self):
        for src in ('mic', 'sample'):
            info = glasses.info(src)
            self.assertEqual((info['api'], info['src'], info['rate']), ('blens/1', src, 16000))
            self.assertIn('pcm16', info['codecs'])

    def test_capture_command_is_audio_only(self):
        args = glasses.capture_command(None, '2')
        self.assertIn(':2', args)
        self.assertEqual(args[args.index('-ac') + 1], '1')
        self.assertEqual(args[args.index('-ar') + 1], '16000')
        self.assertIn('s16le', args)
        self.assertEqual(args[-1], 'pipe:1')
        self.assertIn('-re', glasses.capture_command(Path('x.wav'), None))


class HandshakeTest(unittest.TestCase):
    def test_greets_sends_info_and_waits_for_start(self):
        tx, rx = socket.socketpair()
        with tx, rx:
            phone = FakePhone(rx)
            rx.sendall(READY)
            thread, box = run_in_thread(lambda: glasses.wait_for_start(glasses.handshake(tx, TOKEN, 'sample')))
            line, channel, info = phone.greeting()
            self.assertEqual(line, b'BLENS/1 GLASSES\n')
            self.assertEqual(channel, blens.CH_INFO)
            self.assertEqual(info, glasses.info('sample'))
            phone.control(blens.ping_command(3))
            self.assertEqual(phone.message(), (blens.CH_EVENT, b'{"e":"pong","n":3}'))
            time.sleep(0.1)
            self.assertTrue(thread.is_alive(), 'must keep waiting until START')
            phone.control(blens.start_command(42, blens.CODEC_PCM16))
            thread.join(2)
            self.assertEqual(box.get('result'), {'op': 'start', 'tag': 42, 'codec': 2, 'resume': False})

    def test_invalid_or_old_handshake_cannot_start_capture(self):
        for greeting in (b'WRONG RECEIVER\n', b'BNOTES/1 READY ' + TOKEN.encode() + b'\n',
                         b'BLENS/1 READY ' + b'b' * 32 + b'\n'):
            tx, rx = socket.socketpair()
            with tx, rx, patch.object(glasses, 'capture') as capture:
                rx.sendall(greeting)
                rx.shutdown(socket.SHUT_WR)
                with self.assertRaises(ConnectionError):
                    glasses.stream(tx, TOKEN, [])
                capture.assert_not_called()
                tx.close()
                self.assertEqual(rx.recv(100), b'', 'nothing is sent to an unconfirmed peer')

    def test_start_timeout_and_stop_before_start(self):
        tx, rx = socket.socketpair()
        with tx, rx, patch.object(glasses, 'capture') as capture:
            rx.sendall(READY)
            link = glasses.handshake(tx, TOKEN, 'mic')
            with self.assertRaisesRegex(ConnectionError, 'did not start'):
                glasses.wait_for_start(link, timeout=0.2)
            capture.assert_not_called()
        tx, rx = socket.socketpair()
        with tx, rx, patch.object(glasses, 'capture') as capture:
            rx.sendall(READY + blens.stream_message(blens.CH_CONTROL, blens.stop_command(0)))
            with self.assertRaises(glasses.PhoneStopped):
                glasses.stream(tx, TOKEN, [])
            capture.assert_not_called()


@unittest.skipUnless(shutil.which('ffmpeg'), 'FFmpeg not installed')
class FileReplayTest(unittest.TestCase):
    def test_real_ffmpeg_replay_frames_and_stops_with_end(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'meeting.wav'
            pcm = [(-32768, 0, 32767)[i % 3] for i in range(2000)]
            with wave.open(str(path), 'wb') as wav:
                wav.setparams((1, 2, 16000, 0, 'NONE', 'NONE'))
                wav.writeframes(struct.pack('<%dh' % len(pcm), *pcm))
            tx, rx = socket.socketpair()
            with tx, rx:
                phone = FakePhone(rx)
                rx.sendall(READY + blens.stream_message(blens.CH_CONTROL, blens.start_command(5, blens.CODEC_PCM16)))
                sent = glasses.stream(tx, TOKEN, glasses.capture_command(path, None), 'sample')
                self.assertEqual(sent, 2000)
                phone.greeting()
                messages = phone.rest()
        self.assertEqual(messages[0], (blens.CH_EVENT, blens.json_bytes(glasses.started_event(5, 2, 'sample'))))
        self.assertEqual(audio(messages), [blens.audio_packet(2, 5, 0, pcm[:1600]),
                                           blens.audio_packet(2, 5, 1600, pcm[1600:])])
        self.assertEqual(messages[-1], (blens.CH_EVENT, b'{"e":"stopped","tag":5,"samples":2000,"why":"end"}'))


class LiveStreamTest(unittest.TestCase):
    def start_stream(self, tx, rx, command=ENDLESS_MIC):
        phone = FakePhone(rx)
        rx.sendall(READY + blens.stream_message(blens.CH_CONTROL, blens.start_command(9, blens.CODEC_PCM16)))
        thread, box = run_in_thread(glasses.stream, tx, TOKEN, command, 'mic')
        phone.greeting()
        self.assertEqual(events([phone.message()])[0]['e'], 'started')
        channel, body = phone.message()
        self.assertEqual((channel, body[:6]), (blens.CH_AUDIO, struct.pack('<BBI', 2, 9, 0)))
        self.assertEqual(len(body), 6 + 3200)
        channel, body = phone.message()
        self.assertEqual(body[:6], struct.pack('<BBI', 2, 9, 1600))
        return phone, thread, box

    def test_stop_from_phone_closes_capture_and_reports_phone(self):
        tx, rx = socket.socketpair()
        with tx, rx:
            phone, thread, box = self.start_stream(tx, rx)
            began = time.monotonic()
            phone.control(blens.stop_command(9))
            last = events(phone.rest())[-1]
            thread.join(3)
            self.assertLess(time.monotonic() - began, 2.5)
        self.assertIsInstance(box.get('error'), glasses.PhoneStopped)
        self.assertEqual((last['e'], last['why'], last['tag']), ('stopped', 'phone', 9))
        self.assertGreaterEqual(last['samples'], 3200)

    def test_phone_closing_socket_stops_capture(self):
        tx, rx = socket.socketpair()
        with tx:
            phone, thread, box = self.start_stream(tx, rx)
            phone.reader.close()
            rx.close()
            thread.join(3)
            self.assertFalse(thread.is_alive())
        self.assertIsInstance(box.get('error'), ConnectionResetError)

    def test_failed_microphone_reports_error_then_stopped_mic(self):
        command = [sys.executable, '-c', 'import sys; sys.stdout.buffer.write(bytes(6400)); sys.exit(1)']
        tx, rx = socket.socketpair()
        with tx, rx:
            phone = FakePhone(rx)
            rx.sendall(READY + blens.stream_message(blens.CH_CONTROL, blens.start_command(3, blens.CODEC_PCM16)))
            with self.assertRaises(RuntimeError):
                glasses.stream(tx, TOKEN, command, 'mic')
            phone.greeting()
            messages = phone.rest()
        self.assertEqual(len(audio(messages)), 2)
        self.assertEqual([e['e'] for e in events(messages)], ['started', 'error', 'stopped'])
        self.assertEqual(events(messages)[-1]['why'], 'mic')

    def test_control_c_reports_stopped_mac(self):
        tx, rx = socket.socketpair()
        with tx, rx:
            phone = FakePhone(rx)
            rx.sendall(READY + blens.stream_message(blens.CH_CONTROL, blens.start_command(4, blens.CODEC_PCM16)))
            calls = []

            def interrupted(link, audio_stream, tag, codec):
                calls.append(tag)
                raise KeyboardInterrupt
            with patch.object(glasses, 'send_audio', interrupted), self.assertRaises(KeyboardInterrupt):
                glasses.stream(tx, TOKEN, ENDLESS_MIC, 'mic')
            phone.greeting()
            last = events(phone.rest())[-1]
        self.assertEqual(calls, [4])
        self.assertEqual((last['e'], last['why']), ('stopped', 'mac'))


class SendAudioTest(unittest.TestCase):
    def test_partial_pcm_sample_is_rejected(self):
        tx, rx = socket.socketpair()
        with tx, rx, self.assertRaises(ValueError):
            glasses.send_audio(glasses.Link(tx), io.BytesIO(b'\0'), 1, blens.CODEC_PCM16)

    def test_progress_line_every_second(self):
        tx, rx = socket.socketpair()
        with tx, rx, patch('builtins.print') as printed:
            reader = threading.Thread(target=lambda: rx.makefile('rb').read(), daemon=True)
            reader.start()
            glasses.send_audio(glasses.Link(tx), io.BytesIO(bytes(32000 * 2)), 1, blens.CODEC_PCM16)
        lines = [call.args[0] for call in printed.call_args_list]
        self.assertEqual(lines, ['\rListening  00:01   ·   Stop on the phone to write notes',
                                 '\rListening  00:02   ·   Stop on the phone to write notes'])


if __name__ == '__main__':
    unittest.main()
