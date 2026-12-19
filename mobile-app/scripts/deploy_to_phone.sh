#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
if [[ "${BNOTES_USE_VERIFIED:-0}" == 1 ]]; then
  APK="$ROOT/verified/last-known-good.apk"
  target="$(readlink "$APK")"
  if [[ ! "$target" =~ ^artifacts/([a-f0-9]{64})\.apk$ ]] || [[ "$(shasum -a 256 "$APK" | cut -d ' ' -f 1)" != "${BASH_REMATCH[1]}" ]]; then
    echo "Verified APK missing or damaged. Run scripts/check_release.sh."
    exit 1
  fi
fi
CACHE="$ROOT/models-cache"
PACKAGE=com.lenskart.bnotes
DEST="files/models"

serial="$(python3 "$ROOT/scripts/phone.py" --usb)"
device=(adb -s "$serial")
if ! "${device[@]}" get-state >/dev/null; then
  echo "Reconnect the phone (USB cable, or Wireless debugging) and try again."
  exit 1
fi

files=(
  vad/silero_vad_v5.onnx asr/encoder.int8.onnx asr/decoder.int8.onnx
  asr/joiner.int8.onnx asr/tokens.txt diarization-seg/model.int8.onnx
  diarization-emb/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx
  llm/qwen3-1.7b.litertlm
)
# Older bundles still use the CPU diarizer. Ship the complete verified GPU bundle when present.
if [[ -d "$CACHE/diarization-nemotron" ]]; then
  python3 "$ROOT/scripts/fetch_diarizer.py" --verify-only
  for graph in "$CACHE"/diarization-nemotron/{*.bin,*.tflite,LICENSE,NOTICE}; do
    files+=("diarization-nemotron/${graph##*/}")
  done
fi
for file in "$APK" "${files[@]/#/$CACHE/}"; do
  [[ -s "$file" ]] || { echo "Missing or empty file: $file"; exit 1; }
done

# Check the actual APK. A phone may require an interactive install from Downloads.
stamp="$(shasum -a 256 "$APK" | cut -d ' ' -f 1)"
installed="$("${device[@]}" shell 'apk=$(pm path com.lenskart.bnotes | head -1)
  if [ -n "$apk" ]; then run-as com.lenskart.bnotes sha256sum "${apk#package:}"; fi' 2>/dev/null | cut -d ' ' -f 1 || true)"
if [[ "$stamp" != "$installed" ]]; then
  echo "Installing B-Notes…"
  if ! "${device[@]}" install -r "$APK"; then
    echo "Check the installation prompt on Android, or install the APK from Downloads as described in README.md."
    exit 1
  fi
fi

echo "Checking offline models on the phone…"
"${device[@]}" shell "run-as $PACKAGE mkdir -p $DEST/vad $DEST/asr $DEST/diarization-seg $DEST/diarization-emb $DEST/diarization-nemotron $DEST/llm"
for rel in "${files[@]}"; do
  src="$CACHE/$rel"
  dest="$DEST/$rel"
  bytes="$(stat -f %z "$src")"
  current="$("${device[@]}" shell "run-as $PACKAGE stat -c %s $dest 2>/dev/null" || true)"
  if [[ "$current" != "$bytes" ]]; then
    echo "Copying ${rel}…"
    # Shell-owned Android/data folders can be inaccessible to the app under scoped storage.
    # Stream into the app's own UID and atomically promote only a complete transfer.
    "${device[@]}" shell -T "run-as $PACKAGE sh -c 'cat > $dest.part'" < "$src"
    copied="$("${device[@]}" shell "run-as $PACKAGE stat -c %s $dest.part")"
    [[ "$copied" == "$bytes" ]] || { echo "Incomplete transfer for $rel"; exit 1; }
    "${device[@]}" shell "run-as $PACKAGE mv -f $dest.part $dest"
  fi
done
"${device[@]}" shell am start -n "$PACKAGE/.MainActivity" >/dev/null
echo "B-Notes is ready. Airplane mode is fine: audio comes from B Lens over Bluetooth or the USB cable."
