#!/usr/bin/env bash
# Runs the Mac unit tests (status parser + blens/1 vectors + session state machine), then builds
# and ad-hoc signs "B-Notes Glasses.app" next to this folder. Fails on any test failure.
set -euo pipefail
cd "$(dirname "$0")"
bundle="../B-Notes Glasses.app"
cache="${TMPDIR:-/tmp}/bnotes-swift-modules"
mkdir -p "$cache" "$bundle/Contents/MacOS"
shared=(BridgeStatus.swift BLensProtocol.swift BLensSession.swift)
swiftc -module-cache-path "$cache" "${shared[@]}" BLensTests.swift StatusTests.swift -o "$cache/status-tests"
"$cache/status-tests" ../protocol/vectors.json
swiftc -module-cache-path "$cache" -target arm64-apple-macosx14.0 -O "${shared[@]}" \
  AudioCapture.swift BLensPeripheral.swift GlassesApp.swift -o "$bundle/Contents/MacOS/Glasses"
cp Info.plist "$bundle/Contents/"
codesign --force --sign - "$bundle"
echo "Built $bundle"
