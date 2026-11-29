# QuakeAlert Release Notes Template

> Language: **English** (matches `README.md`). Use plain hyphens (`-`), not em dashes.
> Replace placeholders in `<...>` and remove unused component bullets if a release touches only one area.

```markdown
> [!WARNING]
> **Experimental Release (<Tag>)** - QuakeAlert is an experimental crowdsourced earthquake early-warning project, not a certified public warning service. Do not rely on it as your only source of earthquake warnings.

## What's Changed

- **Android:**
  - <Summary of Android changes and `versionCode` / `versionName`>
- **Firmware (ESP32):**
  - <Summary of firmware changes>
- **Server (Go):**
  - <Summary of server/contract/config changes>
- **Docs & CI:**
  - <Summary of documentation or CI changes>

## Verification & Checksums

- <Automated test / signing / hardware verification notes>

```bash
sha256sum -c SHA256SUMS.txt
```

- `quakealert-<tag>.apk`: `<sha256>`
- `quakealert-esp32-<tag>.bin`: `<sha256>` *(if attached)*
```
