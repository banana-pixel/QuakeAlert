#!/usr/bin/env bash
# Copyright (c) 2026 QuakeAlert contributors.
# SPDX-License-Identifier: AGPL-3.0-or-later

# Lightweight 5-minute VPS health watchdog for QuakeAlert production.
# Checks: containers, public /healthz, root disk %, active verified node heartbeat, TLS cert expiry.
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
DEPLOY_DIR=$(cd "$SCRIPT_DIR/.." && pwd)
ENV_FILE=${ENV_FILE:-"$DEPLOY_DIR/.env.prod"}

read_env() {
    local key=$1
    if [ -f "$ENV_FILE" ]; then
        grep -E "^${key}=" "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'' || true
    fi
}

API_DOMAIN=${API_DOMAIN:-$(read_env API_DOMAIN)}
API_DOMAIN=${API_DOMAIN:-api.quakealert.web.id}
MQTT_DOMAIN=${MQTT_DOMAIN:-$(read_env MQTT_DOMAIN)}
MQTT_DOMAIN=${MQTT_DOMAIN:-broker.quakealert.web.id}
HEALTHCHECKS_WATCHDOG_URL=${HEALTHCHECKS_WATCHDOG_URL:-$(read_env HEALTHCHECKS_WATCHDOG_URL)}

DISK_MAX_PCT=${WATCHDOG_DISK_MAX_PCT:-85}
NODE_STALE_SEC=${WATCHDOG_NODE_STALE_SEC:-300}
CERT_MIN_DAYS=${WATCHDOG_CERT_MIN_DAYS:-14}
REALERT_SEC=${WATCHDOG_REALERT_SEC:-21600}

STATE_FILE=${WATCHDOG_STATE_FILE:-/var/lib/quakealert-watchdog/state}
STATE_DIR=$(dirname "$STATE_FILE")
if ! mkdir -p "$STATE_DIR" 2>/dev/null || [ ! -w "$STATE_DIR" ]; then
    STATE_FILE=/tmp/quakealert-watchdog.state
fi

FAILURES=()
PASS_NOTES=()

# 1. Containers
for c in quakealert-server quakealert-caddy quakealert-mosquitto quakealert-redis quakealert-postgis; do
    state=$(docker inspect -f '{{.State.Status}}' "$c" 2>/dev/null || echo "missing")
    if [ "$state" != "running" ]; then
        FAILURES+=("container:$c=$state")
        continue
    fi
    health=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$c" 2>/dev/null || echo "unknown")
    if [ "$health" != "none" ] && [ "$health" != "healthy" ]; then
        FAILURES+=("container:$c=unhealthy($health)")
    fi
done
PASS_NOTES+=("containers:ok")

# 2. Public /healthz
hz_json=$(curl -fsS --max-time 8 "https://${API_DOMAIN}/healthz" 2>/dev/null || true)
if [ -z "$hz_json" ]; then
    FAILURES+=("healthz:unreachable")
else
    hz_ok=$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); print("ok" if d.get("status")=="ok" and d.get("database")=="ok" and d.get("mqtt")=="ok" else "bad")' "$hz_json" 2>/dev/null || echo "bad")
    if [ "$hz_ok" != "ok" ]; then
        FAILURES+=("healthz:degraded")
    else
        PASS_NOTES+=("healthz:ok")
    fi
fi

# 3. Root disk usage
disk_pct=$(df -P / | awk 'NR==2 {gsub("%",""); print $5}')
if [ -z "$disk_pct" ] || [ "$disk_pct" -ge "$DISK_MAX_PCT" ]; then
    FAILURES+=("disk:${disk_pct:-?}%>=${DISK_MAX_PCT}%")
else
    PASS_NOTES+=("disk:${disk_pct}%")
fi

# 4. Active verified node heartbeat
fresh_nodes=$(docker exec quakealert-postgis psql -U quakealert -d quakealert -tAc \
    "SELECT count(*) FROM iot_nodes WHERE is_active = TRUE AND verified = TRUE AND last_heartbeat >= now() - make_interval(secs => ${NODE_STALE_SEC});" 2>/dev/null | tr -d '[:space:]' || echo "err")
if [ "$fresh_nodes" = "err" ]; then
    FAILURES+=("nodes:db_query_failed")
elif [ "${fresh_nodes:-0}" -lt 1 ]; then
    FAILURES+=("nodes:0_fresh_within_${NODE_STALE_SEC}s")
else
    PASS_NOTES+=("nodes:${fresh_nodes}_fresh")
fi

# 5. TLS certificate expiry
check_cert_days() {
    local host=$1
    local port=$2
    local enddate
    enddate=$(timeout 10 openssl s_client -servername "$host" -connect "${host}:${port}" </dev/null 2>/dev/null \
        | openssl x509 -noout -enddate 2>/dev/null | cut -d= -f2- || true)
    if [ -z "$enddate" ]; then
        FAILURES+=("tls:${host}:${port}_unreachable")
        return
    fi
    local exp_epoch now_epoch days_left
    exp_epoch=$(date -d "$enddate" +%s 2>/dev/null || echo 0)
    now_epoch=$(date +%s)
    days_left=$(( (exp_epoch - now_epoch) / 86400 ))
    if [ "$days_left" -lt "$CERT_MIN_DAYS" ]; then
        FAILURES+=("tls:${host}:${port}_${days_left}d_left")
    else
        PASS_NOTES+=("tls_${host}:${days_left}d")
    fi
}
check_cert_days "$API_DOMAIN" 443
check_cert_days "$MQTT_DOMAIN" 8883

prev_raw="OK"
if [ -f "$STATE_FILE" ]; then
    prev_raw=$(cat "$STATE_FILE" 2>/dev/null || echo "OK")
fi
prev_status=${prev_raw%%|*}

if [ "${#FAILURES[@]}" -eq 0 ]; then
    echo "[watchdog] PASS (${PASS_NOTES[*]})"
    if [ "$prev_status" = "FAIL" ]; then
        "$SCRIPT_DIR/notify-alert.sh" RESOLVED "VPS Health Recovered" "All 5 checks passing (${PASS_NOTES[*]})" || true
    fi
    printf 'OK\n' > "$STATE_FILE"
    if [ -n "$HEALTHCHECKS_WATCHDOG_URL" ]; then
        curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_WATCHDOG_URL%/}" >/dev/null 2>&1 || true
    fi
    exit 0
fi

summary=$(IFS=','; echo "${FAILURES[*]}")
echo "[watchdog] FAIL ($summary)" >&2
now_epoch=$(date +%s)
should_alert=0
ts_to_write=$now_epoch
if [ "$prev_status" != "FAIL" ]; then
    should_alert=1
else
    rest=${prev_raw#*|}
    prev_ts=${rest%%|*}
    prev_summary=${rest#*|}
    if [ "$summary" != "$prev_summary" ] || [ $((now_epoch - ${prev_ts:-0})) -ge "$REALERT_SEC" ]; then
        should_alert=1
    else
        ts_to_write=${prev_ts:-$now_epoch}
    fi
fi

if [ -n "$HEALTHCHECKS_WATCHDOG_URL" ]; then
    curl -fsS -m 10 --retry 2 "${HEALTHCHECKS_WATCHDOG_URL%/}/fail" >/dev/null 2>&1 || true
fi
if [ "$should_alert" -eq 1 ]; then
    "$SCRIPT_DIR/notify-alert.sh" CRITICAL "VPS Health Check Failed" "Failures: ${summary}" || true
fi
printf 'FAIL|%s|%s\n' "$ts_to_write" "$summary" > "$STATE_FILE" || true
exit 1
