#!/bin/bash
# Validate strict ES5 compatibility for Tizen 2.3 WebKit 538.1 and package MirrorCastReceiver.wgt.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="$ROOT/app"
OUT="$ROOT/MirrorCastReceiver.wgt"

echo "▸ Checking strict ES5 syntax"
node --check "$APP_DIR/app.js"
if grep -nE '\b(const|let|class|async|await)\b|=>|`' "$APP_DIR/app.js"; then
    echo "✗ Found ES6 syntax in app.js (Tizen 2.3 requires strict ES5)"
    exit 1
fi
echo "✓ ES5 check passed"

echo "▸ Packaging $OUT"
rm -f "$OUT"
(cd "$APP_DIR" && zip -r "$OUT" . -x ".*" "__MACOSX/*")
unzip -l "$OUT"
echo "✓ Done: $OUT"
