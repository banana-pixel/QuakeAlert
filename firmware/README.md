# QuakeAlert Sensor Node Firmware (ESP32 + MPU6050)

Firmware untuk node sensor gempa berbasis **ESP32** dan akselerometer **MPU6050 (modul GY-521)**.

## Komponen yang Dibutuhkan

- **ESP32 DevKit** (atau board ESP32 kompatibel)
- **Modul MPU6050 (GY-521)**
- Kabel jumper female-to-female (4 buah)

## Tabel Wiring (Pinout)

Sesuai konfigurasi default di [`src/config.h`](src/config.h#L157-L158) (`SDA_PIN 21`, `SCL_PIN 22`):

| Pin MPU6050 (GY-521) | Pin ESP32 | Keterangan |
| --- | --- | --- |
| `VCC` | `3V3` | Sumber daya 3.3V |
| `GND` | `GND` | Ground |
| `SDA` | `GPIO 21` (`D21`) | Jalur data I2C |
| `SCL` | `GPIO 22` (`D22`) | Jalur clock I2C |

> **Catatan:** Pastikan sensor dipasang di permukaan yang kokoh dan rata agar pembacaan getaran stabil.

## Konfigurasi & Upload

1. Salin `src/secrets.h.example` menjadi `src/secrets.h` dan isi kredensial Wi-Fi serta MQTT Anda.
2. Build dan upload menggunakan PlatformIO:
   ```bash
   pio run -t upload
   ```
3. Pantau output serial untuk memastikan inisialisasi MPU6050 berhasil:
   ```bash
   pio device monitor
   ```
