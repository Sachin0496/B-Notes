# B-Notes

The Mac plays the **B Lens** glasses. It sends microphone audio to the Android phone over **Bluetooth LE**, the way real smart glasses do. The phone does everything else: speech recognition, speaker separation and Qwen notes, saved locally. The link never touches an IP network, so the phone stays in **airplane mode with Bluetooth on**, whatever network the Mac is on. The Android APK has no Internet permission.

| Link | Use it for | Network |
| --- | --- | --- |
| **Bluetooth** (default) | Meetings and the judged demo | None. Airplane mode with Bluetooth on. |
| **USB cable** | First install, and a wired fallback | None. Debug builds only. |
| **Phone mic** | Recording without the Mac | None. |

The glasses speak a small versioned API, `blens/1`. See [protocol/BLENS-API.md](protocol/BLENS-API.md) for the GATT layout and the USB framing, which share the same messages.

## Verified offline build

**Fresh GitHub checkout** — run `python3 scripts/restore_offline.py` from this directory on a connected Mac once. It downloads the APK, matching source snapshot, companion and model files from the [offline release](https://github.com/Sachin0496/B-Notes/releases/tag/offline-v1) and verifies them. Use `python3 scripts/restore_offline.py --check` to check an existing copy without network access. The Android app itself needs no Internet permission.

Keep `verified/` inside `mobile-app/`. It uses the local models, scripts and sample audio in the parent folder. Run **verified/Install B-Notes.command** with an unlocked Android phone connected over USB. The installer checks the APK against its archived hash, then copies the app and any missing model files. The APK alone does not include the models. No account or online model download is needed with the supplied cache.

For Bluetooth use **verified/B-Notes Glasses.app** with the matching phone build. Quit any older companion before opening this one so only one B Lens peripheral is advertising. Pair the intended devices when prompted. The phone microphone works independently of the companion.

## Set up once over USB

Leave at least 3 GB free on the phone for the app, the roughly 2 GB model bundle and the language model's first-run cache, plus space for recordings.

1. On Android, enable **Developer options**. On a POCO, tap the OS version repeatedly in **Settings → About phone**. Then turn on **USB debugging** in **Settings → Additional settings → Developer options**.
2. Connect the phone to the Mac with a USB cable and accept the **Allow USB debugging** prompt.
3. Open **verified/B-Notes Glasses.app** and click **Install or update the phone app (USB)**. You can also run `./verified/B-Notes.command --install`. Accept any installation prompt on Android and keep the phone unlocked during the first transfer. Later runs skip unchanged builds and model files.

The cable isn't needed for Bluetooth meetings after this.

## Choose the transcription language

On **Record**, tap the language beside **Live transcript** before starting. **Auto · Hinglish** is the default for mixed conversations. It can show Hindi in Devanagari and English in Latin letters in the same sentence. Choose **English** for an English-only meeting or **Hindi · हिन्दी** for a Hindi meeting. The app remembers the setting on this phone for both the phone mic and glasses.

In Auto, when Hindi script appears, the phone checks an English reading of the same audio against the word times. This uses the same offline model and can take extra CPU time. Live text may change as more words arrive. For important names, numbers or dates, tap the timestamp to check the audio.

## Record a meeting over Bluetooth

1. On the phone, turn on **Airplane mode**, then turn **Bluetooth** back on. Wi-Fi and mobile data stay off.
2. On the Mac, open **B-Notes Glasses**, keep **Bluetooth** and **Mac microphone** selected and wait for **Ready as B Lens**. The first time, allow Bluetooth for B-Notes Glasses. If you miss the prompt, open **System Settings → Privacy & Security → Bluetooth**. The Mac microphone stays off until the phone asks for audio.
3. On the phone, choose **Glasses → Bluetooth** and tap **Connect glasses**. The first time, allow **Nearby devices**. The phone finds B Lens and requests pairing if needed. Check the device names, approve the operating system prompts and wait for the microphone to start. Allow microphone access on the Mac if asked.
4. Words appear as people talk. Tap a speaker chip to name a voice. Tap **Stop & summarize** on the phone to finish recognition and write notes. You can also stop on the Mac; the phone still writes notes from what it received. Speaker labels are refined after recording. Tap a timestamp to replay audio.
5. Review the main points and decisions, then check off assigned tasks and open follow-ups. Open **Library** to revisit saved meetings.

If Bluetooth drops mid-meeting, the phone reconnects for up to 20 seconds. The Mac keeps listening meanwhile and sends what it buffered, so the timeline stays intact. Any audio that is really lost becomes silence of the same length, and the phone tells you.

Ask participants before recording. Recordings use about 1.9 MB per minute. The Library retains audio until deletion by default. Optional 24-hour, 7-day and 30-day expiry runs when the app opens and leaves the written notes intact.

## Record with the phone microphone

Choose **Phone mic** and tap **Start recording**. Allow microphone access when prompted. The phone captures audio while the speech models load. Words appear first, followed by speaker labels as the phone gathers enough speech. Tap **Stop & summarize** to open **Notes**. The summary appears at the top and updates when the on-device model finishes. Open **Library** to revisit it.

## USB cable fallback

In the Mac app choose **USB cable**, or run `./B-Notes.command` (add `--file /path/to/meeting.wav` to replay a file). On the phone choose **Glasses → USB cable** and tap **Connect glasses**. The audio uses the same `blens/1` messages, framed over `adb forward`. The phone accepts only ADB's shell peer and a per-recording token. Ctrl-C on the Mac, or **Stop & summarize** on the phone, ends the session and the notes are still written.

## Try it without recording anyone

On the Mac choose **Try a sample**, then on the phone tap **Connect glasses**. This streams a 20-second synthetic English, Hindi and Hinglish WAV through the same recognition pipeline over Bluetooth or USB, and the phone writes notes when the file ends. The Android **Sample** button is a separate scripted text demonstration that skips speech recognition.

The Android 14 emulator run shows [live transcription](screenshots/live-transcript.png), [three speaker labels](screenshots/speakers.png), [notes and decisions](screenshots/notes.png) and [open follow-ups](screenshots/open-follow-ups.png).

- Automatic recognition can switch scripts. Check names, code-switched words, dates and overlapping speech against the audio. Speaker labels are estimates.
- **Qwen · On device** means the local language model wrote the summary. **Transcript highlights · On device** shows selected points from the meeting when the language model is unavailable or its response is unusable. Tasks without an identified owner stay open. Missing deadlines stay unset.
- B-Notes never switches to the phone microphone automatically. If the timer stays at zero, check the Mac window, Bluetooth on both devices and microphone permission on the Mac.

## Review a meeting

- Tap a timestamp to check the original words. Review a follow-up to change its owner or date, then approve the proposed edit. **Undo edit** reverses the most recent supported edit. Prior confirmed names can appear as suggestions. The original transcript stays unchanged.
- Open **Library** for related commitments across meetings. A unique, high-confidence deadline revision keeps links to both sources. Review ambiguous matches before applying them. Export and deletion require approval for that specific action and meeting.
- From **Notes → Review & score → Score meeting**, compare the draft with an independent reference before editing. Enter one task per line as `send the budget | Priya | Friday`. A dash means explicitly absent. A blank field stays unscored. Optional transcript and speaker timelines measure word and diarization errors separately.
- Mark a live judge recording only for a genuine judge session. The app checks microphone provenance and excludes samples, file replays, unverified sources and owner/date corrections from live scoring. **Results & replay** counts one score per meeting and reports the current version's share of fully matched labeled outcomes. Three live sessions are the minimum for the rubric.
- **Flag a failure** lets you select turns, review the masked excerpt and choose whether to save it locally. A revision change replays saved checks through the guard, extractor and verifier. Failed or stale checks switch new meetings to transcript highlights and require manual review. Remove a saved case if consent changes.
- **Inspector** shows latency, the model route and recording size. Heat, battery, available memory, transcript length and the regression gate can limit Qwen use. Cost projections use editable assumptions. Check them against measured device and support costs before claiming savings.

## Privacy notes

- Audio goes from the Mac to the phone only. No transport in `blens/1` uses Wi-Fi, mobile data or the Internet, and the APK can't open network sockets.
- Android requires a bond before streaming. The companion requires encrypted reads, writes and notifications. The operating systems negotiate pairing, which can vary by device. Always check pairing prompts.
- The Mac accepts one phone at a time and its microphone runs only between the phone's START and STOP.
- USB debugging gives a trusted computer extensive device access. Turn it off when you're done if you like.

## Developer setup

The native companion runs on Apple silicon with macOS 14+. Install and USB mode use Python 3.9+, FFmpeg and Android platform tools. Bluetooth mode needs only the app. The local APK and model cache are separate, and the installer copies them from this folder. Keep **B-Notes Glasses.app** next to its scripts, samples and model cache.

With no device override, one authorized physical phone must be connected. Set `ANDROID_SERIAL` to select a specific phone or emulator. Wireless ADB still works as an advanced path when the Mac and phone share a network:

```sh
./B-Notes.command --pair 192.168.1.30:39567
./B-Notes.command --connect 192.168.1.30:41139 --install
ffmpeg -f avfoundation -list_devices true -i ""
./B-Notes.command --mic 1
```

### Verify and reproduce

Run `./scripts/check_release.sh` to build in a temporary source copy with cached dependencies. It checks the guard model, Python and Swift suites, Android tests, APK signature, permissions and backup policy, then updates `verified/last-known-good.apk`. Use `--check-only` to skip promotion or `--rollback` to restore a prior verified APK when one exists. This command never installs an APK. For a paired companion rebuild, run `./mac/build.sh` and copy the resulting bundle to `verified/` when the companion is idle.

With one authorized ARM64 phone connected, run the following from `mobile-app/`. The checker stages synthetic inputs and native libraries in a temporary ADB directory, then removes them. It leaves the installed app and its private data alone. The full run returns a nonzero status if any expected outcome fails.

```sh
export APK="$PWD/verified/last-known-good.apk"
./scripts/check_offline_meetings.sh --lifecycle
./scripts/check_offline_meetings.sh --llm
```

### Build and test

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
gradle --offline assembleDebug testDebugUnitTest
python3 -m unittest discover -s scripts -v
./mac/build.sh
```

`scripts/blens.py` is the reference implementation of `blens/1`. `python3 scripts/blens.py --write-vectors` regenerates `protocol/vectors.json`. The Kotlin, Swift and Python test suites check their bytes against it. The phone adapters are `audio/BleGlassesSource.kt` (Bluetooth) and `audio/AdbGlassesSource.kt` (USB). A hardware SDK for the real glasses can implement the same `AudioSource` interface. The Python web backend and API keys in the separate desktop project are unused.
