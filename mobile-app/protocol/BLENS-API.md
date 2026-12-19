# B Lens glasses API — `blens/1`

The Mac plays the B Lens glasses. The phone (B-Notes) is the only place that transcribes,
separates speakers and writes notes. The glasses only send microphone audio and session events.
No transport here uses an IP network, so the phone stays in airplane mode for the whole demo.

| Transport | Phone side | Mac side | Codec | When |
| --- | --- | --- | --- | --- |
| **Bluetooth LE** (default) | GATT central | GATT peripheral, advertises `B Lens` | µ-law (16 kB/s) | Airplane mode with Bluetooth on. Works whatever network the Mac is on. |
| **USB cable** (fallback) | `LocalServerSocket` reached through `adb forward` | `scripts/glasses.py` | PCM16 (32 kB/s) | Debug builds. No radio at all. |

`scripts/blens.py` is the executable reference. `protocol/vectors.json` is generated from it
(`python3 scripts/blens.py --write-vectors`). The Swift and Kotlin implementations must reproduce
every vector byte for byte in their unit tests. Do not hand-edit the vectors.

## Messages (transport independent)

Four message kinds exist. Integers are little endian unless stated.

### INFO — glasses → phone, compact UTF-8 JSON

```json
{"api":"blens/1","name":"B Lens","model":"Mac emulator","fw":"1.0.0","rate":16000,"codecs":["mulaw","pcm16"],"src":"mic"}
```

`src` is `mic` or `sample` (the Mac is replaying the bundled WAV). The phone must refuse to stream if
`api` is not `blens/1`. Unknown keys are ignored.

### CONTROL — phone → glasses, binary

| Command | Bytes | Meaning |
| --- | --- | --- |
| START | `01 tag codec flags` | Open the Mac microphone (or start the sample) and stream audio. `tag` is 1–255, chosen at random by the phone for each recording. `codec` is `01` µ-law or `02` PCM16. `flags` bit 0 = RESUME. |
| STOP | `02 tag` | Stop capture. The Mac closes its microphone immediately. |
| PING | `03 n` | Liveness check. The Mac answers with a `pong` event. |

RESUME: after a dropped Bluetooth link the phone reconnects and sends START with the **same tag**
and flag bit 0 set. If the Mac still has that session (it keeps capturing and buffering for up to
20 s after a disconnect), it continues from the first packet it has not delivered, keeping the
sample index running. Otherwise it starts a new session at index 0 and reports `"resumed":false`.
A START with a new tag always stops any previous session first.

### EVENTS — glasses → phone, compact UTF-8 JSON, at most 160 bytes each

| Event | Example |
| --- | --- |
| started | `{"e":"started","tag":7,"codec":"mulaw","spp":320,"src":"mic","resumed":false}` |
| stopped | `{"e":"stopped","tag":7,"samples":960000,"why":"phone"}` — `why` is `phone` (STOP received), `end` (sample file finished), `mac` (stopped on the Mac), or `mic` (microphone failed or permission denied). |
| error | `{"e":"error","tag":7,"msg":"Microphone access is off for B-Notes Glasses."}` |
| busy | `{"e":"busy"}` — another phone owns the glasses. |
| pong | `{"e":"pong","n":3}` |

`samples` in `stopped` is the total number of samples the Mac produced for the session, so the phone
can tell whether audio is still in flight. After `stopped` with `why` = `end`, `mac` or `mic` the
phone finishes the recording itself and writes notes from what it received.

### AUDIO — glasses → phone, binary

```
offset 0   u8   codec        01 = µ-law, 02 = PCM16 LE
offset 1   u8   tag          the tag from START
offset 2   u32  firstIndex   index of the first sample in this packet, counted from 0 at session start
offset 6   ...  payload      µ-law: 1 byte per sample. PCM16: 2 bytes per sample.
```

Mono, 16 000 Hz. A packet carries a whole number of 10 ms blocks (160 samples) except the final
packet of a sample file. The phone:

1. Drops packets whose tag differs from the current recording or whose codec it did not request.
2. Drops packets entirely before the next expected index (duplicates after RESUME). Trims a packet that overlaps it.
3. Inserts zeros for a forward gap (`firstIndex` > expected), so timestamps stay aligned with the room.
   A gap longer than 20 s ends the recording with an error instead.
4. Converts µ-law with the G.711 table, then `sample / 32768f`, and batches into **1600-sample (100 ms)
   chunks** before calling `AudioSource.start`'s callback. `CaptureSession` buffers 300 chunks, so
   smaller chunks would shrink its 30 s safety margin.

G.711 µ-law is the standard table without the zero trap: bias `0x84`, clip `32635`, codes stored
inverted. `mulaw_encode` / `mulaw_decode` in `scripts/blens.py` are normative.

## Bluetooth LE mapping

| Item | Value |
| --- | --- |
| Service | `6E4B0001-B1E5-4A7C-9D2F-3C8E5A1B7D90`, advertised with local name `B Lens` |
| INFO characteristic | `6E4B0002-…` read. Serve long reads with the request offset. |
| CONTROL characteristic | `6E4B0003-…` write with response. Reply `.success`, or `.invalidAttributeValueLength` / `.requestNotSupported` for malformed bytes. |
| EVENTS characteristic | `6E4B0004-…` notify |
| AUDIO characteristic | `6E4B0005-…` notify |

All UUIDs share the suffix `-B1E5-4A7C-9D2F-3C8E5A1B7D90`.

Connection recipe on the phone: scan with a service-UUID filter in low-latency mode (time out after
20 s), `connectGatt(…, autoConnect = false, TRANSPORT_LE)`, `requestMtu(517)`, request
`CONNECTION_PRIORITY_HIGH` and 2M PHY when supported, discover services, read INFO, enable
notifications (CCCD `00002902-0000-1000-8000-00805f9b34fb`) on EVENTS then AUDIO, then write START
with µ-law. Serialize GATT operations; Android allows only one in flight.

Packet size on the Mac: with `max = central.maximumUpdateValueLength`,
`spp = min(320, ((max - 6) / 160) * 160)`. If `spp < 160` (ATT MTU below 169) the Mac sends an
`error` event `Bluetooth link too small. Reconnect the phone.` and does not stream. When
`updateValue` returns `false`, keep the packet and retry from `peripheralManagerIsReady(toUpdateSubscribers:)`.
Never drop a packet because the queue is busy. Cap the backlog at 20 s of audio; beyond that drop
the oldest packets (the phone fills the gap with silence and keeps timestamps correct).

The Mac accepts one phone at a time. A second central that writes START gets `busy`.
The Mac microphone is off until START arrives and closes on STOP, on disconnect after the 20 s
resume window, or when the user stops on the Mac.

Android waits for a Bluetooth bond before starting a stream. The Mac peripheral requires an
encrypted link for INFO reads, CONTROL writes and subscriptions to EVENTS and AUDIO. A failed
or canceled pairing stops setup. The operating systems negotiate the pairing method. The protocol
does not attest peer identity or guarantee a specific LE Secure Connections authentication mode.

## USB stream mapping

The phone listens on the abstract socket `bnotes.glasses.<token>` and writes the token to
`cache/glasses-session`, exactly as before. The Mac reads the token with `run-as`, runs
`adb forward tcp:0 localabstract:bnotes.glasses.<token>` and connects. Only a shell or root peer is accepted.

1. Phone → Mac: ASCII line `BLENS/1 READY <token>\n`.
2. Mac → phone: ASCII line `BLENS/1 GLASSES\n`, then an INFO message.
3. After that every message in both directions is `[u16 big-endian length][channel u8][body]`, where
   length counts the channel byte plus the body. Channels: `I` 0x49 INFO, `C` 0x43 CONTROL,
   `E` 0x45 EVENTS, `A` 0x41 AUDIO.
4. The phone sends START with codec PCM16. The Mac sends `started`, AUDIO packets of 1600 samples
   (100 ms), and finally `stopped`, then closes the socket. If the phone closes the socket (Stop on
   the phone) the Mac stops capture.

Bodies are byte-identical to the Bluetooth characteristic values.
