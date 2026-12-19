#!/usr/bin/env bash
# Run the debug-only speech benchmark with a synthetic fixture on an authorized ARM64 Android phone.
# No app install, microphone, private recordings, connections to speech services, or LLM.
set -euo pipefail
cd "$(dirname "$0")/.."
mode=${1:-file}
profile=${2:-auto}
threads=${3:-4}
loops=${4:-1}
case "$mode" in live|file) ;; *) echo "Use live or file" >&2; exit 2;; esac
case "$profile" in gpu|mixed|cpu|auto) ;; *) echo "Use gpu, mixed, cpu or auto" >&2; exit 2;; esac
[[ "$threads" =~ ^[1-8]$ && "$loops" =~ ^[1-9][0-9]?$|^1[0-7][0-9]$|^180$ ]] || exit 2
apk=app/build/outputs/apk/debug/app-debug.apk
if [[ "${SKIP_BUILD:-0}" != 1 ]]; then gradle --offline :app:assembleDebug; fi
[[ -s "$apk" ]]
if [[ "$profile" != cpu ]]; then python3 scripts/fetch_diarizer.py --verify-only; fi
[[ $(adb shell getprop ro.product.cpu.abi | tr -d '\r') == arm64-v8a ]]
temp=$(mktemp -d)
remote=$(adb shell 'mktemp -d /data/local/tmp/bnotes-speech.XXXXXXXX' | tr -d '\r')
[[ "$remote" =~ ^/data/local/tmp/bnotes-speech\.[A-Za-z0-9]+$ ]]
trap 'rm -rf -- "$temp"; adb shell "rm -rf -- $remote" >/dev/null || true' EXIT
unzip -qoj "$apk" "lib/arm64-v8a/*.so" -d "$temp/lib"
adb shell "mkdir -p $remote/models"
adb push "$apk" "$remote/bench.apk"
adb push "$temp/lib" "$remote/"
if [[ "${STRESS:-0}" == 1 ]]; then
  python3 scripts/speech_stress_fixture.py "$temp/handoff.wav"
  adb push "$temp/handoff.wav" "$remote/in.wav"
else
  adb push samples/three-voices.wav "$remote/in.wav"
fi
folders=(models-cache/asr models-cache/vad models-cache/diarization-emb models-cache/diarization-seg)
if [[ "$profile" != cpu ]]; then folders+=(models-cache/diarization-nemotron); fi
adb push "${folders[@]}" "$remote/models/"
# Android 14+ requires read-only dex. The extracted native libraries are loaded locally.
adb shell "cd $remote && chmod 444 bench.apk && LD_LIBRARY_PATH=$remote/lib CLASSPATH=$remote/bench.apk app_process -Djava.library.path=$remote/lib /system/bin com.lenskart.bnotes.speech.SpeechBenchmark $mode $profile $threads $loops no"
