#!/usr/bin/env bash
# Copyright (c) 2026 QuakeAlert contributors.
# SPDX-License-Identifier: AGPL-3.0-or-later

# =============================================================================
# Menyalin sertifikat ACME milik hostname broker dari volume Caddy ke direktori
# yang dibaca Mosquitto, lalu memuat ulang broker.
#
# Mengapa menyalin dan tidak memount volume Caddy langsung: Caddy menulis kunci
# privat sebagai 0600 milik root, sementara Mosquitto berjalan sebagai uid 1883
# dan akan gagal start ketika tidak bisa membacanya. Menyamakannya berarti
# melonggarkan izin kunci milik reverse proxy — memindahkan satu salinan dengan
# pemilik yang tepat lebih murah daripada itu.
#
# Jalankan setelah `docker compose up` pertama, lalu sekali sebulan dari cron —
# Caddy memperpanjang pada 30 hari terakhir, jadi jadwal harian pun tidak
# berlebihan:
#   17 4 * * * /opt/quakealert/deploy/scripts/sync-mqtt-certs.sh >> /var/log/quakealert-certsync.log 2>&1
#
# Idempoten: keluar 0 tanpa menyentuh apa pun bila sertifikatnya belum berubah,
# sehingga cron tidak me-reload broker setiap hari tanpa alasan.
# =============================================================================
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
cd "$SCRIPT_DIR/.."

ENV_FILE=${ENV_FILE:-.env.prod}
COMPOSE=${COMPOSE:-docker compose -f docker-compose.prod.yml --env-file "$ENV_FILE"}

# MQTT_DOMAIN dibaca dari .env.prod agar hanya ada satu tempat yang menyebut
# hostname broker (Caddyfile membacanya dari env yang sama).
if [ -f "$ENV_FILE" ]; then
    MQTT_DOMAIN=$(grep -E '^MQTT_DOMAIN=' "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'')
fi
: "${MQTT_DOMAIN:?MQTT_DOMAIN belum di-set (di $ENV_FILE atau environment)}"

CERT_DIR=mosquitto/certs
STAGE=$(mktemp -d)
if [ -z "${HEALTHCHECKS_CERTSYNC_URL:-}" ] && [ -f "$ENV_FILE" ]; then
    HEALTHCHECKS_CERTSYNC_URL=$(grep -E '^HEALTHCHECKS_CERTSYNC_URL=' "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'' || true)
fi
HEALTHCHECKS_CERTSYNC_URL=${HEALTHCHECKS_CERTSYNC_URL:-}
if [ -n "$HEALTHCHECKS_CERTSYNC_URL" ]; then
    curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_CERTSYNC_URL%/}/start" >/dev/null 2>&1 || true
fi

cleanup() {
    local rc=$?
    rm -rf "$STAGE"
    if [ "$rc" -ne 0 ]; then
        if [ -n "${HEALTHCHECKS_CERTSYNC_URL:-}" ]; then
            curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_CERTSYNC_URL%/}/fail" >/dev/null 2>&1 || true
        fi
        "$SCRIPT_DIR/notify-alert.sh" CRITICAL "MQTT Cert Sync Failed" "sync-mqtt-certs.sh exited with code $rc" || true
    fi
}
trap cleanup EXIT

# Cari sertifikat aktif di seluruh direktori issuer ACME Caddy (Let's Encrypt
# maupun ZeroSSL fallback otomatis) agar tidak macet saat Caddy berpindah CA.
echo "[certsync] menarik sertifikat untuk ${MQTT_DOMAIN} dari volume caddy"
REMOTE_CRT=$(
    # shellcheck disable=SC2086
    $COMPOSE exec -T caddy sh -c '
        domain="$1"
        best=""
        best_exp=0
        for crt in /data/caddy/certificates/*/"$domain"/"$domain".crt; do
            [ -f "$crt" ] || continue
            end=$(openssl x509 -in "$crt" -noout -enddate 2>/dev/null | cut -d= -f2- || true)
            if [ -n "$end" ]; then
                exp=$(date -d "$end" +%s 2>/dev/null || echo 0)
            else
                exp=0
            fi
            if [ -z "$best" ] || [ "$exp" -gt "$best_exp" ]; then
                best="$crt"
                best_exp="$exp"
            fi
        done
        if [ -n "$best" ]; then
            printf "%s\n" "$best"
        fi
    ' _ "$MQTT_DOMAIN" | tr -d '\r'
)
if [ -z "$REMOTE_CRT" ]; then
    echo "[certsync] GAGAL: sertifikat untuk ${MQTT_DOMAIN} tidak ditemukan di volume caddy" >&2
    exit 1
fi
REMOTE_KEY="${REMOTE_CRT%.crt}.key"

# `cat` di dalam container Caddy: file-nya milik root di sana, dan container ini
# sudah punya akses sah ke penyimpanannya sendiri.
# shellcheck disable=SC2086
$COMPOSE exec -T caddy sh -c 'cat "$1"' _ "$REMOTE_CRT" > "$STAGE/server.crt"
# shellcheck disable=SC2086
$COMPOSE exec -T caddy sh -c 'cat "$1"' _ "$REMOTE_KEY" > "$STAGE/server.key"

# Sertifikat kosong berarti Caddy belum menerbitkannya (DNS belum mengarah, atau
# port 80 tertutup). Berhenti SEBELUM menimpa sertifikat lama yang masih sah:
# broker yang jalan dengan sertifikat kedaluwarsa masih menerima node, broker
# dengan sertifikat kosong tidak menerima siapa pun.
for f in server.crt server.key; do
    if [ ! -s "$STAGE/$f" ]; then
        echo "[certsync] GAGAL: $f kosong — Caddy belum menerbitkan sertifikat untuk ${MQTT_DOMAIN}" >&2
        exit 1
    fi
done

# Pastikan pasangan sertifikat & kunci privat benar-benar cocok sebelum install.
crt_pub=$(openssl x509 -in "$STAGE/server.crt" -pubkey -noout 2>/dev/null | openssl sha256)
key_pub=$(openssl pkey -in "$STAGE/server.key" -pubout 2>/dev/null | openssl sha256)
if [ -z "$crt_pub" ] || [ "$crt_pub" != "$key_pub" ]; then
    echo "[certsync] GAGAL: server.crt dan server.key tidak cocok" >&2
    exit 1
fi

mkdir -p "$CERT_DIR"
if cmp -s "$STAGE/server.crt" "$CERT_DIR/server.crt" &&
   cmp -s "$STAGE/server.key" "$CERT_DIR/server.key"; then
    echo "[certsync] tidak ada perubahan; broker tidak di-reload"
    if [ -n "$HEALTHCHECKS_CERTSYNC_URL" ]; then
        curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_CERTSYNC_URL%/}" >/dev/null 2>&1 || true
    fi
    exit 0
fi

install -m 0644 "$STAGE/server.crt" "$CERT_DIR/server.crt"
install -m 0640 "$STAGE/server.key" "$CERT_DIR/server.key"
# uid/gid 1883 adalah user `mosquitto` di dalam image eclipse-mosquitto.
if ! chown 1883:1883 "$CERT_DIR/server.crt" "$CERT_DIR/server.key"; then
    echo "[certsync] GAGAL: chown 1883:1883 gagal pada $CERT_DIR (jalankan sebagai root)" >&2
    exit 1
fi

echo "[certsync] sertifikat diperbarui; memuat ulang mosquitto"
# SIGHUP memuat ulang konfigurasi DAN sertifikat tanpa memutus koneksi yang ada.
$COMPOSE kill -s HUP mosquitto
echo "[certsync] selesai"
if [ -n "$HEALTHCHECKS_CERTSYNC_URL" ]; then
    curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_CERTSYNC_URL%/}" >/dev/null 2>&1 || true
fi
