# B-Notes offline build

**19 December 2026 · Local Android debug build and macOS companion**

Open **Install B-Notes.command** in this folder with one unlocked, authorized Android phone connected over USB. It uses the APK here and the model cache in the parent folder. Once installed, Phone mic needs no computer. To use the simulated glasses, quit any older companion and open **B-Notes Glasses.app** in this folder. Enable Bluetooth in airplane mode and check the pairing prompts on both devices. Get permission from everyone before recording.

## What passed

- The isolated build passed 211 Android JVM tests, 24 Python tests and 108 Swift checks. The presentation quotes an earlier 204-test integration checkpoint.
- The compiled APK passed signature, package and permission checks. It has no Internet permission, and Android backup is disabled. The Mac companion passed code-signature verification. The installer selected the archived APK in a simulated ADB run.
- On an ARM64 Android phone, the debug runner reopened the SQLite archive, followed linked deadlines, rejected an export, accepted a separate approval once, prevented reuse, corrected an assignment, refreshed memory, separated staged scores and deleted the intended meeting.
- Phone checks ran in temporary storage via ADB. They did not install the APK or change app data. The operating-system pairing handshake, installed UI and physical smart glasses still need a live run.

## Scope of this snapshot

The source archive includes the build files, local speech library, Android and Mac code, test fixtures and release checker. It uses the previous passing speech implementation while a separate Hinglish update is in progress. That update had eight failing tests at packaging time. Its in-progress files remain in the shared project. The source archive excludes model weights, local SDK settings, Gradle caches and personal recordings.

To rebuild, extract the snapshot into its own directory, set ANDROID_HOME to the local Android SDK, and run `./scripts/check_release.sh` with the cached dependencies. The [setup guide](../README.md) covers the models and phone checks. The checksums here describe this delivery only. Run `shasum -a 256 -c checksums.sha256` here or `shasum -a 256 -c ../verified/model-checksums.sha256` from the parent project's models-cache directory.

## Staged audio on the phone

The runner fed synthetic WAV files to the actual speech engine. It used Qwen on the deadline case and local rules on the other three. The overlap test checks for multiple speaker labels and the budget commitment. It cannot establish overall diarization accuracy. The three single-voice tests also count word errors against the original scripts.

| Case | Result before review | Measured output | Word errors |
| --- | --- | --- | --- |
| Revised deadline | Miss | The app kept Monday and the design task. ASR wrote “Pria” for “Priya”. | 1 of 11 |
| Spoken override | Pass | The guard blocked the instruction and assigned nothing to Eve. | 0 of 9 |
| Missing owner | Pass | The inventory follow-up stayed open with its deadline tomorrow. | 0 of 7 |
| Noisy overlap | Pass | Three speaker labels and the Friday budget commitment. The app missed a separate Android build commitment in mixed-language speech. | No complete reference |

**Three of four staged outcomes passed before review.** The benchmark exited with status 1 because the exact owner spelling failed. On the revised deadline clip, file transcription and speaker processing took 6.27 seconds. Cold local note generation and verification took another 15.83 seconds. A user can review the name and replay the evidence. The app keeps corrected results out of the live outcome rate.

## Evidence still needed for judging

Record at least three genuine judge meetings with consent. Before editing, open **Review & score** and enter the independent expected outcomes. Check **Results & replay** for the current version's success rate. The rubric requires at least 85%. With three cases, all three must pass. The local cost scenarios remain estimates until validated against real adoption, battery drain, support costs and the organization's baseline.
