#!/usr/bin/env bash
# Copyright (c) 2026 QuakeAlert contributors.
# SPDX-License-Identifier: GPL-3.0-or-later

set -euo pipefail

if [ "$#" -ne 4 ]; then
    echo "Usage: $0 <version> <firmware.bin> <private_key.pem> <output_dir>" >&2
    exit 1
fi

VERSION=$1
BIN_PATH=$2
PRIV_KEY=$3
OUT_DIR=$4

if [ ! -f "$BIN_PATH" ]; then
    echo "ERROR: firmware binary not found: $BIN_PATH" >&2
    exit 1
fi
if [ ! -f "$PRIV_KEY" ]; then
    echo "ERROR: private key not found: $PRIV_KEY" >&2
    exit 1
fi

mkdir -p "$OUT_DIR"
OUT_BIN="$OUT_DIR/quakealert-${VERSION}.bin"
OUT_MANIFEST="$OUT_DIR/manifest.json"
cp "$BIN_PATH" "$OUT_BIN"

SIZE=$(wc -c < "$OUT_BIN" | tr -d '[:space:]')
SHA256=$(sha256sum "$OUT_BIN" | awk '{print $1}')
CANONICAL="ota|v1|${VERSION}|${SIZE}|${SHA256}"
URL="https://api.quakealert.web.id/firmware/quakealert-${VERSION}.bin"

TMP_SIG=$(mktemp)
TMP_PUB=$(mktemp)
trap 'rm -f "$TMP_SIG" "$TMP_PUB"' EXIT

printf '%s' "$CANONICAL" | openssl dgst -sha256 -sign "$PRIV_KEY" -out "$TMP_SIG"
SIG_B64=$(base64 -w0 "$TMP_SIG")

openssl ec -in "$PRIV_KEY" -pubout -out "$TMP_PUB" 2>/dev/null
printf '%s' "$CANONICAL" | openssl dgst -sha256 -verify "$TMP_PUB" -signature "$TMP_SIG" >/dev/null

cat > "$OUT_MANIFEST" <<EOF
{
  "version": "${VERSION}",
  "url": "${URL}",
  "size": ${SIZE},
  "sha256": "${SHA256}",
  "signature": "${SIG_B64}"
}
EOF

echo "[sign-ota] wrote $OUT_BIN ($SIZE bytes)"
echo "[sign-ota] wrote $OUT_MANIFEST (signature verified)"
