#!/bin/bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd -P)"
export BNOTES_USE_VERIFIED=1
exec "$root/B-Notes.command" "$@"
