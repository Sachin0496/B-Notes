#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
exec ./B-Notes.command --install
