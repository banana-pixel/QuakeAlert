#!/usr/bin/env bash
# Copyright (c) 2026 QuakeAlert contributors.
# SPDX-License-Identifier: AGPL-3.0-or-later

set -euo pipefail

cd "$(dirname "$0")/.."

BACKUP_DIR=${BACKUP_DIR:-/var/backups/quakealert}
RETENTION_DAYS=${RETENTION_DAYS:-14}
R2_REMOTE=${R2_REMOTE:-r2}
R2_BUCKET=${R2_BUCKET:-quakealert-backups}
R2_RETENTION=${R2_RETENTION:-30d}
ENV_FILE=${ENV_FILE:-.env.prod}
CONTAINER=${PG_CONTAINER:-quakealert-postgis}

mkdir -p "$BACKUP_DIR"

PGPASS=$(grep -E '^POSTGRES_PASSWORD=' "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'')
: "${PGPASS:?POSTGRES_PASSWORD belum di-set di $ENV_FILE}"

STAMP=$(date -u +%Y%m%dT%H%M%SZ)
OUT="$BACKUP_DIR/quakealert_${STAMP}.sql.gz"
TMP="${OUT}.tmp"

docker exec -e PGPASSWORD="$PGPASS" "$CONTAINER" \
    pg_dump -U quakealert -d quakealert --no-owner --no-privileges \
    | gzip -9 > "$TMP"

if [ ! -s "$TMP" ]; then
    rm -f "$TMP"
    echo "[backup-db] GAGAL: hasil dump kosong" >&2
    exit 1
fi

mv "$TMP" "$OUT"
chmod 600 "$OUT"

# Arsipkan rahasia & konfigurasi produksi (tidak ada di git) untuk off-site backup.
CFG_OUT="$BACKUP_DIR/quakealert_config_${STAMP}.tar.gz"
CFG_TMP="${CFG_OUT}.tmp"
tar -czf "$CFG_TMP" \
    "$ENV_FILE" \
    secrets \
    mosquitto/passwd \
    mosquitto/aclfile
mv "$CFG_TMP" "$CFG_OUT"
chmod 600 "$CFG_OUT"

find "$BACKUP_DIR" -maxdepth 1 -name 'quakealert_*.sql.gz' -type f -mtime +"$RETENTION_DAYS" -delete
find "$BACKUP_DIR" -maxdepth 1 -name 'quakealert_config_*.tar.gz' -type f -mtime +"$RETENTION_DAYS" -delete
echo "[backup-db] selesai lokal: $OUT ($(du -h "$OUT" | cut -f1)), $CFG_OUT ($(du -h "$CFG_OUT" | cut -f1))"

if command -v rclone >/dev/null 2>&1 && rclone listremotes 2>/dev/null | grep -qx "${R2_REMOTE}:"; then
    rclone copy "$OUT" "${R2_REMOTE}:${R2_BUCKET}/db/" --no-check-dest --s3-no-check-bucket
    rclone copy "$CFG_OUT" "${R2_REMOTE}:${R2_BUCKET}/config/" --no-check-dest --s3-no-check-bucket
    rclone delete "${R2_REMOTE}:${R2_BUCKET}/db/" --min-age "$R2_RETENTION" --s3-no-check-bucket >/dev/null 2>&1 || true
    rclone delete "${R2_REMOTE}:${R2_BUCKET}/config/" --min-age "$R2_RETENTION" --s3-no-check-bucket >/dev/null 2>&1 || true
    echo "[backup-db] upload ke ${R2_REMOTE}:${R2_BUCKET} selesai"
fi
