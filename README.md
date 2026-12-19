# B-Notes

B-Notes turns an in-person conversation into speaker-labeled notes, decisions and follow-ups on an Android phone. If someone changes “Friday” to “Monday,” you can open the task and replay the words behind the change. A request without an owner stays unassigned.

[Presentation (PDF)](presentation/B-Notes.pdf) · [Editable slides](presentation/B-Notes.pptx) · [Phone test results](mobile-app/verified/Validation.md) · [Android setup](mobile-app/README.md) · [Third-party notices](mobile-app/THIRD-PARTY.md)

<p>
  <img src="mobile-app/screenshots/live-transcript.png" width="23%" alt="Live transcript on Android">
  <img src="mobile-app/screenshots/speakers.png" width="23%" alt="Speaker labels and timestamps">
  <img src="mobile-app/screenshots/notes.png" width="23%" alt="Summary and decisions">
  <img src="mobile-app/screenshots/open-follow-ups.png" width="23%" alt="Follow-ups with an owner or open for assignment">
</p>

## Try the Android app

The phone handles transcription, speaker labeling and note generation offline. Use its microphone or stream audio from the Mac companion, which simulates B Lens glasses over Bluetooth Low Energy. The [Bluetooth protocol](mobile-app/protocol/BLENS-API.md) also supports USB replay. Physical glasses have not been tested.

**One-time setup on a Mac** requires Python 3.9+, Android platform tools and an unlocked Android phone with USB debugging enabled. The companion targets Apple silicon and macOS 14 or later. Allow about 2.3 GB for the [release files](https://github.com/Sachin0496/B-Notes/releases/tag/offline-v1) on the Mac and at least 3 GB of free space on the phone.

```sh
git clone https://github.com/Sachin0496/B-Notes.git
cd B-Notes
python3 mobile-app/scripts/restore_offline.py
./mobile-app/verified/B-Notes.command --install
```

The restore script downloads missing release assets, checks their SHA-256 digests and verifies the Mac companion signature on macOS. To recheck files without a network connection, add `--check`. The APK needs the separate model files. The USB installer copies them to the phone.

1. Turn on airplane mode and choose **Phone mic**. For the glasses demo, turn Bluetooth back on, open **mobile-app/verified/B-Notes Glasses.app** and select **Glasses → Bluetooth** on Android.
2. Get everyone's consent before recording. Try saying “I will send the budget by Friday. Actually, make that Monday.” Then say “Someone should check inventory tomorrow.”
3. Choose **Stop & summarize**. Check the revised deadline and the open inventory task. Tap a timestamp to hear the source. Review the proposed export before approving it.

The verified demo passed three of four staged audio checks. It preserved the revised deadline but transcribed “Priya” as “Pria.” The [exact build snapshot](https://github.com/Sachin0496/B-Notes/releases/download/offline-v1/source-snapshot.zip) predates the [newer Hinglish evaluation](mobile-app/HINGLISH-EVALUATION.md) on the main branch.

## Web demo

Open [B-Notes](http://127.0.0.1:5173/) and choose a sample meeting, or paste a transcript and select **Create notes**. **Cautious** lets you review a draft before saving. Use **New meeting** to start a separate session.

Samples run locally. For typed transcripts, the web demo can use a provider configured in `app/.env`. Select **Simulate offline** before submitting to keep processing local. Browser dictation may use an online speech service.

To restart the API from the project root, run the following in one terminal.

```sh
cd app
.venv/bin/uvicorn backend.main:app --host 127.0.0.1 --port 8000 --reload
```

Start the web interface in another terminal.

```sh
cd app/frontend
npm run dev -- --host 127.0.0.1 --port 5173 --strictPort
```

For a fresh setup, use Python 3.12 or later to create `app/.venv`. Install the web project with `.venv/bin/python -m pip install -e .` from `app/` and run `npm ci` in `app/frontend/`. API keys are optional.

## Checks

From `app/`, run `.venv/bin/python -m pytest -q` and `.venv/bin/python -m evals.run_eval`. From `app/frontend/`, run `npm run build`. The [native setup guide](mobile-app/README.md#verify-and-reproduce) covers the Android and Mac checks.
