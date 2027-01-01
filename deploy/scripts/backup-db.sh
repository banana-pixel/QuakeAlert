#!/usr/bin/env bash
# Copyright (c) 2026 QuakeAlert contributors.
# SPDX-License-Identifier: AGPL-3.0-or-later

set -euo pipefail
umask 077

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
cd "$SCRIPT_DIR/.."

BACKUP_DIR=${BACKUP_DIR:-/var/backups/quakealert}
RETENTION_DAYS=${RETENTION_DAYS:-14}
R2_REMOTE=${R2_REMOTE:-r2}
R2_BUCKET=${R2_BUCKET:-quakealert-backups}
R2_RETENTION=${R2_RETENTION:-30d}
REQUIRE_R2=${REQUIRE_R2:-true}
ENV_FILE=${ENV_FILE:-.env.prod}
CONTAINER=${PG_CONTAINER:-quakealert-postgis}
MQTT_CONTAINER=${MQTT_CONTAINER:-quakealert-mosquitto}

mkdir -p "$BACKUP_DIR"

STAMP=$(date -u +%Y%m%dT%H%M%SZ)
OUT="$BACKUP_DIR/quakealert_${STAMP}.sql.gz"
TMP="${OUT}.tmp"
ENC_OUT="${OUT}.gpg"

CFG_OUT="$BACKUP_DIR/quakealert_config_${STAMP}.tar.gz"
CFG_TMP="${CFG_OUT}.tmp"
ENC_CFG_OUT="${CFG_OUT}.gpg"
DYNSEC_DIR=$(mktemp -d)
DYNSEC_FILE="$DYNSEC_DIR/dynamic-security.json"

HEALTHCHECKS_BACKUP_URL=${HEALTHCHECKS_BACKUP_URL:-}
cleanup() {
    local rc=$?
    rm -f "$TMP" "$CFG_TMP" "$OUT" "$CFG_OUT"
    rm -rf "$DYNSEC_DIR"
    if [ "$rc" -ne 0 ]; then
        rm -f "$ENC_OUT" "$ENC_CFG_OUT"
        if [ -n "${HEALTHCHECKS_BACKUP_URL:-}" ]; then
            curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_BACKUP_URL%/}/fail" >/dev/null 2>&1 || true
        fi
        "$SCRIPT_DIR/notify-alert.sh" CRITICAL "Backup DB Failed" "backup-db.sh exited with code $rc" || true
    fi
}
trap cleanup EXIT

PGPASS=$(grep -E '^POSTGRES_PASSWORD=' "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'')
: "${PGPASS:?POSTGRES_PASSWORD belum di-set di $ENV_FILE}"

if [ -z "${BACKUP_ENCRYPTION_KEY:-}" ] && [ -f "$ENV_FILE" ]; then
    BACKUP_ENCRYPTION_KEY=$(grep -E '^BACKUP_ENCRYPTION_KEY=' "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'' || true)
fi
: "${BACKUP_ENCRYPTION_KEY:?BACKUP_ENCRYPTION_KEY belum di-set di env atau $ENV_FILE}"

if [ -z "${HEALTHCHECKS_BACKUP_URL:-}" ] && [ -f "$ENV_FILE" ]; then
    HEALTHCHECKS_BACKUP_URL=$(grep -E '^HEALTHCHECKS_BACKUP_URL=' "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'' || true)
fi
if [ -n "$HEALTHCHECKS_BACKUP_URL" ]; then
    curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_BACKUP_URL%/}/start" >/dev/null 2>&1 || true
fi

docker exec -e PGPASSWORD="$PGPASS" "$CONTAINER" \
    pg_dump -U quakealert -d quakealert --no-owner --no-privileges \
    | gzip -9 > "$TMP"

if [ "$(gzip -dc "$TMP" | head -c 1 | wc -c)" -eq 0 ]; then
    echo "[backup-db] GAGAL: hasil dump kosong" >&2
    exit 1
fi

mv "$TMP" "$OUT"
chmod 600 "$OUT"

# Snapshot Mosquitto DynSec (satu-satunya tempat password MQTT per-node).
CFG_ITEMS=("$ENV_FILE" "secrets")
if [ -f "mosquitto/passwd" ]; then
    CFG_ITEMS+=("mosquitto/passwd")
fi
if [ -f "mosquitto/aclfile" ]; then
    CFG_ITEMS+=("mosquitto/aclfile")
fi
if docker exec "$MQTT_CONTAINER" test -f /mosquitto/data/dynamic-security.json 2>/dev/null; then
    docker exec "$MQTT_CONTAINER" cat /mosquitto/data/dynamic-security.json > "$DYNSEC_FILE"
    if [ ! -s "$DYNSEC_FILE" ]; then
        echo "[backup-db] GAGAL: snapshot dynamic-security.json kosong" >&2
        exit 1
    fi
    CFG_ITEMS+=(-C "$DYNSEC_DIR" "dynamic-security.json")
fi

# Arsipkan rahasia & konfigurasi produksi (tidak ada di git) untuk off-site backup.
tar -czf "$CFG_TMP" "${CFG_ITEMS[@]}"
mv "$CFG_TMP" "$CFG_OUT"
chmod 600 "$CFG_OUT"

# Enkripsi kedua arsip dengan AES-256 sebelum disimpan/diunggah ke R2.
gpg --batch --yes --symmetric --cipher-algo AES256 --passphrase-fd 3 -o "$ENC_OUT" "$OUT" 3<<<"$BACKUP_ENCRYPTION_KEY"
gpg --batch --yes --symmetric --cipher-algo AES256 --passphrase-fd 3 -o "$ENC_CFG_OUT" "$CFG_OUT" 3<<<"$BACKUP_ENCRYPTION_KEY"
chmod 600 "$ENC_OUT" "$ENC_CFG_OUT"
rm -f "$OUT" "$CFG_OUT"

find "$BACKUP_DIR" -maxdepth 1 -name 'quakealert_*.sql.gz*' -type f -mtime +"$RETENTION_DAYS" -delete
find "$BACKUP_DIR" -maxdepth 1 -name 'quakealert_config_*.tar.gz*' -type f -mtime +"$RETENTION_DAYS" -delete
echo "[backup-db] selesai lokal: $ENC_OUT ($(du -h "$ENC_OUT" | cut -f1)), $ENC_CFG_OUT ($(du -h "$ENC_CFG_OUT" | cut -f1))"

if command -v rclone >/dev/null 2>&1 && rclone listremotes 2>/dev/null | grep -qx "${R2_REMOTE}:"; then
    rclone copy "$ENC_OUT" "${R2_REMOTE}:${R2_BUCKET}/db/" --no-check-dest --s3-no-check-bucket
    rclone copy "$ENC_CFG_OUT" "${R2_REMOTE}:${R2_BUCKET}/config/" --no-check-dest --s3-no-check-bucket
    rclone delete "${R2_REMOTE}:${R2_BUCKET}/db/" --min-age "$R2_RETENTION" --s3-no-check-bucket >/dev/null 2>&1 || true
    rclone delete "${R2_REMOTE}:${R2_BUCKET}/config/" --min-age "$R2_RETENTION" --s3-no-check-bucket >/dev/null 2>&1 || true
    echo "[backup-db] upload ke ${R2_REMOTE}:${R2_BUCKET} selesai"
elif [ "$REQUIRE_R2" = "true" ]; then
    echo "[backup-db] GAGAL: rclone atau remote '${R2_REMOTE}:' tidak tersedia (set REQUIRE_R2=false untuk bypass lokal)" >&2
    exit 1
else
    echo "[backup-db] PERINGATAN: upload R2 dilewati (REQUIRE_R2=${REQUIRE_R2})" >&2
fi

if [ -n "$HEALTHCHECKS_BACKUP_URL" ]; then
    curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_BACKUP_URL%/}" >/dev/null 2>&1 || true
fi
