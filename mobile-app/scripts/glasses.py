#!/usr/bin/env python3
"""Mac microphone → B-Notes over the USB cable (ADB forward), speaking blens/1.

The phone listens on a per-recording abstract socket; adbd connects into it, so the phone
needs no network at all. See protocol/BLENS-API.md, "USB stream mapping".
"""
import argparse
import os
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
from contextlib import contextmanager
from pathlib import Path

import blens
import phone

PACKAGE = "com.lenskart.bnotes"
PACKET_SAMPLES = 1600            # 100 ms per AUDIO packet over USB
FRAME_BYTES = PACKET_SAMPLES * 2  # PCM16 from FFmpeg
START_TIMEOUT = 20               # seconds the phone has to send START after INFO
GLASSES_LINE = b"BLENS/1 GLASSES\n"


class PhoneStopped(ConnectionResetError):
    """The phone sent STOP or closed the socket."""


def capture_command(file, mic):
    source = (["-re", "-i", str(file)] if file else
              ["-f", "avfoundation", "-i", ":" + mic])
    return ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", *source,
            "-vn", "-flush_packets", "1", "-ac", "1", "-ar", "16000", "-f", "s16le", "pipe:1"]


def info(src):
    return {"api": blens.API, "name": blens.ADVERTISED_NAME, "model": "Mac emulator", "fw": "1.0.0",
            "rate": blens.SAMPLE_RATE, "codecs": ["mulaw", "pcm16"], "src": src}


def started_event(tag, codec, src, resume=False):
    event = {"e": "started", "tag": tag, "codec": blens.CODEC_NAMES[codec], "spp": PACKET_SAMPLES, "src": src}
    if resume:
        event["resumed"] = False  # USB keeps no session across connections
    return event


def audio_packet(codec, tag, first_index, block):
    """AUDIO body for raw s16le bytes; identical to blens.audio_packet for the same samples."""
    if codec == blens.CODEC_PCM16:
        return struct.pack("<BBI", codec, tag, first_index & 0xFFFFFFFF) + block
    samples = struct.unpack("<%dh" % (len(block) // 2), block)
    return blens.audio_packet(codec, tag, first_index & 0xFFFFFFFF, samples)


class Link:
    """Framed blens/1 messages over the forwarded socket. Sends are thread safe."""

    def __init__(self, sock):
        self.sock = sock
        self.reader = sock.makefile("rb")
        self.lock = threading.Lock()
        self.open = True

    def send(self, channel, body):
        with self.lock:
            if not self.open:
                raise BrokenPipeError("link closed")
            self.sock.sendall(blens.stream_message(channel, body))

    def event(self, **fields):
        self.send(blens.CH_EVENT, blens.json_bytes(fields))

    def try_event(self, **fields):
        try:
            self.event(**fields)
            return True
        except OSError:
            return False

    def read(self):
        """Next (channel, body), or None when the phone closed the socket."""
        try:
            return blens.read_stream_message(self.reader)
        except EOFError:
            return None

    def close(self):
        with self.lock:
            self.open = False
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


def handshake(sock, token, src):
    expected = f"BLENS/1 READY {token}\n".encode("ascii")
    sock.settimeout(15)
    link = Link(sock)  # one buffered reader for the whole connection, so no byte is lost
    try:
        line = link.reader.readline(len(expected))
    except socket.timeout:
        raise ConnectionError("The phone did not confirm this recording session.") from None
    if line.startswith(b"BNOTES/1"):
        raise ConnectionError("The phone runs an older B-Notes. Update it with ./B-Notes.command --install.")
    if line != expected:
        raise ConnectionError("The phone did not confirm this recording session.")
    sock.sendall(GLASSES_LINE + blens.stream_message(blens.CH_INFO, blens.json_bytes(info(src))))
    return link


def wait_for_start(link, timeout=START_TIMEOUT):
    """Return the parsed START command. The Mac microphone stays closed until it arrives."""
    link.sock.settimeout(timeout)
    try:
        while True:
            message = link.read()
            if message is None:
                raise PhoneStopped("Recording stopped on the phone.")
            channel, body = message
            if channel != blens.CH_CONTROL:
                continue
            try:
                command = blens.parse_command(body)
            except ValueError:
                continue
            if command["op"] == "start":
                if command["codec"] not in blens.CODEC_NAMES or not 1 <= command["tag"] <= 255:
                    link.try_event(e="error", tag=command["tag"], msg="Unsupported audio format.")
                    raise ConnectionError("The phone asked for an unsupported audio format.")
                return command
            if command["op"] == "stop":
                raise PhoneStopped("Recording stopped on the phone.")
            if command["op"] == "ping":
                link.event(e="pong", n=command["n"])
    except socket.timeout:
        raise ConnectionError("The phone did not start the recording. Tap Connect glasses again.") from None
    finally:
        link.sock.settimeout(None)


def watch_phone(link, tag, stop_capture, state):
    """Phone → Mac messages while streaming: STOP, PING, or socket close."""
    while True:
        try:
            message = link.read()
        except (OSError, ValueError):
            message = None
        if message is None:
            state["phone"] = "closed"
            break
        channel, body = message
        if channel != blens.CH_CONTROL:
            continue
        try:
            command = blens.parse_command(body)
        except ValueError:
            continue
        if command["op"] == "stop" and command["tag"] == tag:
            state["phone"] = "stop"
            break
        if command["op"] == "ping":
            link.try_event(e="pong", n=command["n"])
    stop_capture()


@contextmanager
def capture(command):
    with subprocess.Popen(command, stdout=subprocess.PIPE) as proc:
        def stop():
            if proc.poll() is None:
                proc.terminate()
        try:
            yield proc, stop
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    proc.kill()


def send_audio(link, audio, tag, codec):
    """Send FFmpeg's s16le stream as AUDIO packets. Returns the number of samples sent."""
    sent = 0
    while block := audio.read(FRAME_BYTES):
        if len(block) % 2:
            raise ValueError("Incomplete PCM sample")
        link.send(blens.CH_AUDIO, audio_packet(codec, tag, sent, block))
        sent += len(block) // 2
        if sent % blens.SAMPLE_RATE == 0:
            minutes, seconds = divmod(sent // blens.SAMPLE_RATE, 60)
            print(f"\rListening  {minutes:02}:{seconds:02}   ·   Stop on the phone to write notes", end="", flush=True)
    return sent


def stream(sock, token, command, src="mic"):
    link = handshake(sock, token, src)
    start = wait_for_start(link)
    tag, codec = start["tag"], start["codec"]
    print("Connected to B-Notes. Starting audio input…", flush=True)
    state = {"phone": None}
    sent = 0
    try:
        with capture(command) as (proc, stop_capture):
            watcher = threading.Thread(target=watch_phone, args=(link, tag, stop_capture, state), daemon=True)
            watcher.start()
            link.event(**started_event(tag, codec, src, start["resume"]))
            try:
                sent = send_audio(link, proc.stdout, tag, codec)
            except OSError:
                if state["phone"] is None:
                    state["phone"] = "closed"
                stop_capture()
            result = proc.wait()
    except KeyboardInterrupt:
        link.try_event(e="stopped", tag=tag, samples=sent, why="mac")
        link.close()
        raise
    if state["phone"]:
        if state["phone"] == "stop":
            link.try_event(e="stopped", tag=tag, samples=sent, why="phone")
        link.close()
        raise PhoneStopped("Recording stopped on the phone.")
    if result != 0:
        if src == "sample":
            link.try_event(e="error", tag=tag, msg="The Mac could not play the sample file.")
        else:
            link.try_event(e="error", tag=tag, msg="The Mac microphone stopped. Check microphone access on the Mac.")
        link.try_event(e="stopped", tag=tag, samples=sent, why="mic")
        link.close()
        raise RuntimeError("Audio input stopped. Check microphone access or try --mic INDEX.")
    link.event(e="stopped", tag=tag, samples=sent, why="end")
    link.close()
    return sent


def adb(*args, check=True):
    serial = os.environ.get("ANDROID_SERIAL")
    selector = ["-s", serial] if serial else ["-d"]
    result = subprocess.run(["adb", *selector, *args], capture_output=True, text=True, timeout=10)
    if check and result.returncode:
        raise RuntimeError(result.stderr.strip() or result.stdout.strip() or "Phone connection failed")
    return result.stdout.strip()


@contextmanager
def connected_phone():
    if adb("get-state") != "device":
        raise RuntimeError("Connect an authorized phone with a USB cable.")
    if not adb("shell", "pm", "path", PACKAGE):
        raise RuntimeError("Install B-Notes first with ./B-Notes.command --install.")
    adb("shell", "am", "start", "-n", PACKAGE + "/.MainActivity")
    print("On the phone choose Glasses and tap Connect glasses. The Mac mic stays off until then.", flush=True)
    while True:
        token = adb("exec-out", "run-as", PACKAGE, "cat", "cache/glasses-session", check=False)
        if re.fullmatch("[0-9a-f]{32}", token):
            break
        time.sleep(0.6)
        adb("get-state")
    port = adb("forward", "tcp:0", "localabstract:bnotes.glasses." + token)
    try:
        with socket.create_connection(("127.0.0.1", int(port)), timeout=5) as link:
            yield link, token
    finally:
        adb("forward", "--remove", "tcp:" + port, check=False)


def _interrupt(signum, frame):
    raise KeyboardInterrupt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--file", type=Path, help="Replay a local audio file in real time instead of opening the mic")
    source.add_argument("--mic", default="default", help="macOS AVFoundation audio device index (default: system input)")
    args = parser.parse_args()
    if args.file and not args.file.is_file():
        parser.error("Audio file not found")
    if not shutil.which("adb") or not shutil.which("ffmpeg"):
        parser.error("Install Android platform tools and FFmpeg before starting.")
    signal.signal(signal.SIGTERM, _interrupt)  # quitting the Mac app ends the session like Control-C
    try:
        if not os.environ.get("ANDROID_SERIAL"):
            os.environ["ANDROID_SERIAL"] = phone.current_phone(prefer_usb=True)
        with connected_phone() as (link, token):
            stream(link, token, capture_command(args.file.resolve() if args.file else None, args.mic),
                   "sample" if args.file else "mic")
    except KeyboardInterrupt:
        print("\nStopped. B-Notes will finish any audio received.")
    except (BrokenPipeError, ConnectionResetError):
        print("\nPhone ended the stream.")
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as exc:
        print(f"\nB-Notes could not stream audio. {exc}", file=sys.stderr)
        return 1
    else:
        print("\nAudio sent. Review notes on the phone.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
