#!/usr/bin/env bash
# Copyright (c) 2026 QuakeAlert contributors.
# SPDX-License-Identifier: AGPL-3.0-or-later

# Initializes /mosquitto/data/dynamic-security.json inside the Mosquitto data
# volume with the server, legacy shared-node, and monitor accounts + ACLs.
# Must be run before starting Mosquitto with mosquitto_dynamic_security.so.
set -euo pipefail

cd "$(dirname "$0")/.."

ENV_FILE=${ENV_FILE:-.env.prod}
IMAGE=${MOSQUITTO_IMAGE:-eclipse-mosquitto:2@sha256:fa12172a051310efe5bcb7a6a11b77bd5faacb82cbacd7742aa758bf024fd8e4}
DATA_VOL=${MOSQUITTO_DATA_VOLUME:-deploy_mosquitto_data}

read_env() {
    local key=$1
    grep -E "^${key}=" "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '"'"'"'' || true
}

SRV_USER=${MQTT_SERVER_USER:-$(read_env MQTT_SERVER_USER)}
SRV_USER=${SRV_USER:-quakealert-server}
SRV_PASS=${MQTT_SERVER_PASSWORD:-$(read_env MQTT_SERVER_PASSWORD)}
: "${SRV_PASS:?MQTT_SERVER_PASSWORD belum di-set di $ENV_FILE}"

NODE_USER=${MQTT_NODE_USER:-$(read_env MQTT_NODE_USER)}
NODE_USER=${NODE_USER:-quakealert-node}
NODE_PASS=${MQTT_NODE_PASSWORD:-$(read_env MQTT_NODE_PASSWORD)}
: "${NODE_PASS:?MQTT_NODE_PASSWORD belum di-set di $ENV_FILE}"

MON_USER=${MQTT_MONITOR_USER:-$(read_env MQTT_MONITOR_USER)}
MON_USER=${MON_USER:-quakealert-monitor}
MON_PASS=${MQTT_MONITOR_PASSWORD:-$(read_env MQTT_MONITOR_PASSWORD)}
: "${MON_PASS:?MQTT_MONITOR_PASSWORD belum di-set di $ENV_FILE}"

docker volume create "$DATA_VOL" >/dev/null

docker run --rm -i \
    -v "${DATA_VOL}:/mosquitto/data" \
    -e SRV_USER="$SRV_USER" \
    -e SRV_PASS="$SRV_PASS" \
    -e NODE_USER="$NODE_USER" \
    -e NODE_PASS="$NODE_PASS" \
    -e MON_USER="$MON_USER" \
    -e MON_PASS="$MON_PASS" \
    "$IMAGE" sh -eu <<'EOS'
CONF=/mosquitto/data/dynamic-security.json
if [ ! -s "$CONF" ]; then
    mosquitto_ctrl dynsec init "$CONF" "$SRV_USER" "$SRV_PASS"
fi
chown 1883:1883 "$CONF"
chmod 0600 "$CONF"

cat > /tmp/dynsec-bootstrap.conf <<'EOF'
listener 1883 127.0.0.1
allow_anonymous false
plugin /usr/lib/mosquitto_dynamic_security.so
plugin_opt_config_file /mosquitto/data/dynamic-security.json
EOF

mosquitto -c /tmp/dynsec-bootstrap.conf -d
trap 'pkill -TERM mosquitto || true' EXIT
sleep 1

ctrl() {
    mosquitto_ctrl -h 127.0.0.1 -p 1883 -u "$SRV_USER" -P "$SRV_PASS" dynsec "$@"
}

ctrl createRole quakealert-server-role 2>/dev/null || true
ctrl addRoleACL quakealert-server-role subscribePattern "sensor/#" allow
ctrl addRoleACL quakealert-server-role publishClientSend "sensor/+/command" allow
ctrl addClientRole "$SRV_USER" quakealert-server-role 10 2>/dev/null || true

ctrl createRole quakealert-legacy-node-role 2>/dev/null || true
ctrl addRoleACL quakealert-legacy-node-role publishClientSend "sensor/+/trigger" allow
ctrl addRoleACL quakealert-legacy-node-role publishClientSend "sensor/+/heartbeat" allow
ctrl addRoleACL quakealert-legacy-node-role publishClientSend "sensor/+/status" allow
ctrl addRoleACL quakealert-legacy-node-role subscribePattern "sensor/+/command" allow
ctrl createClient "$NODE_USER" -p "$NODE_PASS" 2>/dev/null || ctrl setClientPassword "$NODE_USER" "$NODE_PASS"
ctrl addClientRole "$NODE_USER" quakealert-legacy-node-role 1 2>/dev/null || true

ctrl createRole quakealert-monitor-role 2>/dev/null || true
ctrl addRoleACL quakealert-monitor-role subscribePattern '$SYS/#' allow
ctrl createClient "$MON_USER" -p "$MON_PASS" 2>/dev/null || ctrl setClientPassword "$MON_USER" "$MON_PASS"
ctrl addClientRole "$MON_USER" quakealert-monitor-role 1 2>/dev/null || true

chown 1883:1883 "$CONF"
chmod 0600 "$CONF"
EOS

echo "[init-mqtt-dynsec] initialized dynamic-security.json in volume $DATA_VOL"
