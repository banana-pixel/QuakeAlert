# Panduan Update Versi Aplikasi di Production (`prod`)

Setiap kali merilis versi baru aplikasi Android (misalnya setelah tag `vX.Y.Z-beta.N` selesai di-build di GitHub Actions), perbarui konfigurasi server produksi agar notifikasi update di dalam aplikasi mengarah ke versi dan tautan unduhan terbaru.

## 1. Login ke Server `prod`

```bash
ssh prod
cd /opt/quakealert/deploy
```

## 2. Backup `.env.prod` (Disarankan)

```bash
cp .env.prod .env.prod.bak-$(date +%Y%m%d)
```

## 3. Ubah 3 Variabel di `.env.prod`

Pastikan ketiga variabel berikut sesuai dengan `versionCode`, `versionName`, dan tag GitHub Release terbaru:

```env
APP_LATEST_VERSION_CODE=<versionCode baru>
APP_LATEST_VERSION_NAME=<versionName baru>
APP_DOWNLOAD_URL=https://github.com/banana-pixel/QuakeAlert/releases/tag/v<versionName baru>
```

Contoh untuk `0.9.0-beta.9` (`versionCode = 10`):

```env
APP_LATEST_VERSION_CODE=10
APP_LATEST_VERSION_NAME=0.9.0-beta.9
APP_DOWNLOAD_URL=https://github.com/banana-pixel/QuakeAlert/releases/tag/v0.9.0-beta.9
```

## 4. Terapkan Perubahan

Recreate container `server` agar environment variable baru terbaca:

```bash
docker compose --env-file .env.prod -f docker-compose.prod.yml up -d --no-deps server
```

## 5. Verifikasi

Pastikan container `quakealert-server` berjalan normal:

```bash
docker ps --filter name=quakealert-server
```
