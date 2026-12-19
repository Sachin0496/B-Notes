#!/usr/bin/env python3
"""Reference implementation of the B Lens glasses API (blens/1).

This file is the executable source of truth for protocol/BLENS-API.md. The Swift
(Mac glasses) and Kotlin (phone) implementations must match these bytes exactly;
protocol/vectors.json is generated from this module with:

    python3 scripts/blens.py --write-vectors
"""
import json
import struct
import sys
from pathlib import Path

API = "blens/1"
SAMPLE_RATE = 16000

# GATT layout (Bluetooth LE transport). The Mac is the peripheral, the phone the central.
SERVICE_UUID = "6E4B0001-B1E5-4A7C-9D2F-3C8E5A1B7D90"
INFO_UUID = "6E4B0002-B1E5-4A7C-9D2F-3C8E5A1B7D90"     # read      JSON device info
CONTROL_UUID = "6E4B0003-B1E5-4A7C-9D2F-3C8E5A1B7D90"  # write     binary commands, with response
EVENTS_UUID = "6E4B0004-B1E5-4A7C-9D2F-3C8E5A1B7D90"   # notify    JSON events
AUDIO_UUID = "6E4B0005-B1E5-4A7C-9D2F-3C8E5A1B7D90"    # notify    binary audio packets
ADVERTISED_NAME = "B Lens"

CODEC_MULAW = 0x01  # G.711 mu-law, 1 byte per sample (Bluetooth default, 16 kB/s)
CODEC_PCM16 = 0x02  # signed 16-bit little endian, 2 bytes per sample (USB default)
CODEC_NAMES = {CODEC_MULAW: "mulaw", CODEC_PCM16: "pcm16"}

OP_START = 0x01  # [0x01, tag, codec, flags]
OP_STOP = 0x02   # [0x02, tag]
OP_PING = 0x03   # [0x03, n]
FLAG_RESUME = 0x01

AUDIO_HEADER = 6  # [codec u8][tag u8][first sample index u32 LE]

# USB stream transport: every message is [u16 BE length][channel u8][body], length counts channel + body.
CH_INFO = 0x49     # 'I'  Mac -> phone
CH_CONTROL = 0x43  # 'C'  phone -> Mac
CH_EVENT = 0x45    # 'E'  Mac -> phone
CH_AUDIO = 0x41    # 'A'  Mac -> phone
MAX_STREAM_MESSAGE = 65535

_BIAS = 0x84
_CLIP = 32635


def mulaw_encode(sample):
    """ITU-T G.711 mu-law without the optional zero trap. sample: int in [-32768, 32767]."""
    if not -32768 <= sample <= 32767:
        raise ValueError("sample out of int16 range")
    sign = 0x80 if sample < 0 else 0
    magnitude = min(-sample if sign else sample, _CLIP) + _BIAS
    exponent = max(((magnitude >> 7) & 0xFF).bit_length() - 1, 0)
    mantissa = (magnitude >> (exponent + 3)) & 0x0F
    return ~(sign | (exponent << 4) | mantissa) & 0xFF


def mulaw_decode(code):
    if not 0 <= code <= 255:
        raise ValueError("mu-law code out of range")
    code = ~code & 0xFF
    exponent = (code >> 4) & 0x07
    magnitude = ((((code & 0x0F) << 3) + _BIAS) << exponent) - _BIAS
    return -magnitude if code & 0x80 else magnitude


def encode_samples(codec, samples):
    if codec == CODEC_MULAW:
        return bytes(mulaw_encode(s) for s in samples)
    if codec == CODEC_PCM16:
        return struct.pack("<%dh" % len(samples), *samples)
    raise ValueError("unknown codec")


def decode_samples(codec, payload):
    if codec == CODEC_MULAW:
        return [mulaw_decode(b) for b in payload]
    if codec == CODEC_PCM16:
        if len(payload) % 2:
            raise ValueError("odd PCM16 payload")
        return list(struct.unpack("<%dh" % (len(payload) // 2), payload))
    raise ValueError("unknown codec")


def audio_packet(codec, tag, first_index, samples):
    if not 1 <= tag <= 255 or not 0 <= first_index <= 0xFFFFFFFF:
        raise ValueError("bad tag or index")
    return struct.pack("<BBI", codec, tag, first_index) + encode_samples(codec, samples)


def parse_audio_packet(packet):
    if len(packet) <= AUDIO_HEADER:
        raise ValueError("audio packet too short")
    codec, tag, first_index = struct.unpack_from("<BBI", packet)
    return codec, tag, first_index, decode_samples(codec, packet[AUDIO_HEADER:])


def start_command(tag, codec, resume=False):
    return bytes([OP_START, tag, codec, FLAG_RESUME if resume else 0])


def stop_command(tag):
    return bytes([OP_STOP, tag])


def ping_command(n):
    return bytes([OP_PING, n & 0xFF])


def parse_command(body):
    if len(body) >= 4 and body[0] == OP_START:
        return {"op": "start", "tag": body[1], "codec": body[2], "resume": bool(body[3] & FLAG_RESUME)}
    if len(body) >= 2 and body[0] == OP_STOP:
        return {"op": "stop", "tag": body[1]}
    if len(body) >= 2 and body[0] == OP_PING:
        return {"op": "ping", "n": body[1]}
    raise ValueError("unknown command")


def json_bytes(obj):
    """Compact UTF-8 JSON as sent on INFO and EVENTS."""
    return json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def stream_message(channel, body):
    if len(body) + 1 > MAX_STREAM_MESSAGE:
        raise ValueError("stream message too long")
    return struct.pack("!HB", len(body) + 1, channel) + body


def read_stream_message(reader):
    """Read one message from a binary file-like object. Returns None on clean EOF between messages."""
    head = reader.read(2)
    if not head:
        return None
    if len(head) < 2:
        raise EOFError("truncated length")
    (length,) = struct.unpack("!H", head)
    if length < 1:
        raise ValueError("empty stream message")
    data = reader.read(length)
    if len(data) < length:
        raise EOFError("truncated message")
    return data[0], data[1:]


def vectors():
    pcm_inputs = [0, 1, -1, 2, -2, 100, -100, 1000, -1000, 4095, -4096, 8000, -8000,
                  12345, -12345, 20000, -20000, 32124, -32124, 32635, -32635, 32767, -32768]
    ramp = [round(12000 * ((i % 40) - 20) / 20) for i in range(320)]
    return {
        "api": API,
        "sampleRate": SAMPLE_RATE,
        "uuids": {"service": SERVICE_UUID, "info": INFO_UUID, "control": CONTROL_UUID,
                  "events": EVENTS_UUID, "audio": AUDIO_UUID},
        "mulawEncode": [{"pcm": s, "code": mulaw_encode(s)} for s in pcm_inputs],
        "mulawDecodeTable": [mulaw_decode(c) for c in range(256)],
        "packets": [
            {"name": "mulaw 4 samples", "codec": CODEC_MULAW, "tag": 7, "firstIndex": 0,
             "pcm": [0, 1000, -1000, 32767],
             "hex": audio_packet(CODEC_MULAW, 7, 0, [0, 1000, -1000, 32767]).hex()},
            {"name": "mulaw index above 2^24", "codec": CODEC_MULAW, "tag": 255, "firstIndex": 16777217,
             "pcm": [-32768, 5],
             "hex": audio_packet(CODEC_MULAW, 255, 16777217, [-32768, 5]).hex()},
            {"name": "pcm16 3 samples", "codec": CODEC_PCM16, "tag": 1, "firstIndex": 3200,
             "pcm": [-32768, 0, 32767],
             "hex": audio_packet(CODEC_PCM16, 1, 3200, [-32768, 0, 32767]).hex()},
            {"name": "mulaw 20 ms ramp", "codec": CODEC_MULAW, "tag": 42, "firstIndex": 320,
             "pcm": ramp, "hex": audio_packet(CODEC_MULAW, 42, 320, ramp).hex()},
        ],
        "commands": [
            {"name": "start mulaw", "hex": start_command(7, CODEC_MULAW).hex()},
            {"name": "start pcm16 resume", "hex": start_command(9, CODEC_PCM16, resume=True).hex()},
            {"name": "stop", "hex": stop_command(7).hex()},
            {"name": "ping", "hex": ping_command(3).hex()},
        ],
        "streamMessages": [
            {"name": "control start over USB", "hex": stream_message(CH_CONTROL, start_command(7, CODEC_PCM16)).hex()},
            {"name": "event started over USB",
             "hex": stream_message(CH_EVENT, json_bytes({"e": "started", "tag": 7, "codec": "pcm16", "spp": 1600, "src": "mic"})).hex()},
        ],
    }


if __name__ == "__main__":
    if sys.argv[1:] == ["--write-vectors"]:
        out = Path(__file__).resolve().parent.parent / "protocol" / "vectors.json"
        out.parent.mkdir(exist_ok=True)
        out.write_text(json.dumps(vectors(), indent=1) + "\n")
        print(out)
    else:
        print(__doc__)
