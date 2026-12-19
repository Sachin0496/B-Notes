#!/usr/bin/env bash
# B-Notes on the Mac.
#   ./B-Notes.command                 install/update the phone, then stream the Mac mic over USB
#   ./B-Notes.command --file F.wav    same, but replay an audio file instead of the mic
#   ./B-Notes.command --install       install/update the app and models on the phone, then exit
#   ./B-Notes.command --pair IP:PORT / --connect IP:PORT [...]   advanced: wireless ADB
set -euo pipefail
cd "$(dirname "$0")"
export PATH="/opt/homebrew/bin:/usr/local/bin:$HOME/Library/Android/sdk/platform-tools:$PATH"
echo "B-Notes  ·  Glasses audio"
echo "Keep the phone unlocked and connected. Press Control-C to exit."
command -v adb >/dev/null || { echo "Missing adb. See README.md for setup."; exit 1; }
command -v python3 >/dev/null || { echo "Missing python3. See README.md for setup."; exit 1; }
if [[ "${1:-}" == "--pair" ]]; then
  exec python3 ./scripts/phone.py --pair "${2:-}"
elif [[ "${1:-}" == "--connect" ]]; then
  ANDROID_SERIAL="$(python3 ./scripts/phone.py --connect "${2:-}")"
  shift 2
else
  ANDROID_SERIAL="$(python3 ./scripts/phone.py --usb)"
fi
export ANDROID_SERIAL
install_only=false
if [[ "${1:-}" == "--install" ]]; then
  install_only=true
  shift
fi
if ! $install_only; then
  command -v ffmpeg >/dev/null || { echo "Missing ffmpeg. See README.md for setup."; exit 1; }
fi
./scripts/deploy_to_phone.sh
if $install_only; then
  exit 0
fi
exec python3 ./scripts/glasses.py "$@"
