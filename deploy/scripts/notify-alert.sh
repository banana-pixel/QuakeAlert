#!/usr/bin/env bash
# Copyright (c) 2026 QuakeAlert contributors.
# SPDX-License-Identifier: AGPL-3.0-or-later

# Sends an operational alert to Discord and/or Telegram when configured.
# Usage: notify-alert.sh <severity> <title> <message>
set -euo pipefail

if [ "$#" -lt 3 ]; then
    echo "Usage: $0 <severity> <title> <message>" >&2
    exit 1
fi

SEVERITY=$1
TITLE=$2
MESSAGE=$3

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
DEPLOY_DIR=$(cd "$SCRIPT_DIR/.." && pwd)
ENV_FILE=${ENV_FILE:-"$DEPLOY_DIR/.env.prod"}

read_env() {
    local key=$1
    if [ -f "$ENV_FILE" ]; then
        grep -E "^${key}=" "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'' || true
    fi
}

DISCORD_URL=${ALERT_DISCORD_WEBHOOK_URL:-$(read_env ALERT_DISCORD_WEBHOOK_URL)}
TG_TOKEN=${ALERT_TELEGRAM_BOT_TOKEN:-$(read_env ALERT_TELEGRAM_BOT_TOKEN)}
TG_CHAT_ID=${ALERT_TELEGRAM_CHAT_ID:-$(read_env ALERT_TELEGRAM_CHAT_ID)}

HOST=$(hostname 2>/dev/null || echo "unknown")
NOW_UTC=$(date -u +"%Y-%m-%dT%H:%M:%SZ")
FULL_TEXT="[QuakeAlert][${SEVERITY}] ${TITLE}
${MESSAGE}
Host: ${HOST} | UTC: ${NOW_UTC}"

if [ -n "$DISCORD_URL" ]; then
    PAYLOAD=$(python3 -c 'import json,sys; print(json.dumps({"content": sys.argv[1]}))' "$FULL_TEXT" 2>/dev/null || true)
    if [ -n "$PAYLOAD" ]; then
        curl -fsS --max-time 10 -H "Content-Type: application/json" -d "$PAYLOAD" "$DISCORD_URL" >/dev/null 2>&1 || true
    fi
fi

if [ -n "$TG_TOKEN" ] && [ -n "$TG_CHAT_ID" ]; then
    curl -fsS --max-time 10 \
        -d "chat_id=${TG_CHAT_ID}" \
        --data-urlencode "text=${FULL_TEXT}" \
        "https://api.telegram.org/bot${TG_TOKEN}/sendMessage" >/dev/null 2>&1 || true
fi
