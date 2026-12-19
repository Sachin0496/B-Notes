#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
exec ./B-Notes.command --file "$PWD/samples/three-voices.wav"
