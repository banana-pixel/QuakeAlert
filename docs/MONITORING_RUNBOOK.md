# QuakeAlert Monitoring & Alerting Runbook

QuakeAlert uses a three-layer monitoring setup so failures are caught both **from outside the VPS** and **from inside**:

| Layer | Schedule | What It Checks | Scripts / Workflows |
|---|---|---|---|
| **External Uptime** | Every 15 min | `GET /healthz`, `GET /api/v1/app/version`, TLS cert expiry (`< 14d`) on `api.quakealert.web.id:443` & `broker.quakealert.web.id:8883` | [`.github/workflows/uptime-monitor.yml`](../.github/workflows/uptime-monitor.yml) |
| **VPS Watchdog** | Every 5 min (`quakealert-watchdog.timer`) | All 5 Docker containers (`running` + `healthy`), `/healthz`, root disk (`< 85%`), active verified node heartbeat (`<= 300s`), TLS cert expiry (`< 14d`) | [`deploy/scripts/health-watchdog.sh`](../deploy/scripts/health-watchdog.sh) |
| **Dead-Man's Switches** | Daily (`03:15` / `04:17` UTC) | Daily GPG-encrypted DB/secret backup & daily MQTT cert sync | [`deploy/scripts/backup-db.sh`](../deploy/scripts/backup-db.sh), [`deploy/scripts/sync-mqtt-certs.sh`](../deploy/scripts/sync-mqtt-certs.sh) |

---

## 2-Minute Setup (Optional Webhooks & Healthchecks.io)

1. **On `prod` (`/opt/quakealert/deploy/.env.prod`):**
   Add any of the following that you want active:
   ```bash
   ALERT_DISCORD_WEBHOOK_URL=https://discord.com/api/webhooks/...
   # and/or Telegram:
   ALERT_TELEGRAM_BOT_TOKEN=123456:ABC...
   ALERT_TELEGRAM_CHAT_ID=123456789

   # Healthchecks.io ping URLs:
   HEALTHCHECKS_BACKUP_URL=https://hc-ping.com/<uuid-backup>
   HEALTHCHECKS_CERTSYNC_URL=https://hc-ping.com/<uuid-certsync>
   HEALTHCHECKS_WATCHDOG_URL=https://hc-ping.com/<uuid-watchdog>
   ```
2. **In GitHub Repository Secrets** (for `.github/workflows/uptime-monitor.yml`):
   Add `ALERT_DISCORD_WEBHOOK_URL` and/or `ALERT_TELEGRAM_BOT_TOKEN` + `ALERT_TELEGRAM_CHAT_ID`.

---

## Testing Alerts

On `prod`:

```bash
/opt/quakealert/deploy/scripts/notify-alert.sh INFO "Test Alert" "QuakeAlert alerting works"
```
