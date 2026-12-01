# Plan Beta 15 — Updates Scope & Multi-Language (i18n)

Status: **Implemented** (target `v0.9.0-beta.15`)

## 1. Perbaikan Label & Cakupan Siaran (`Nasional` vs `Global`)

Masalah saat ini (`beta.14`):
- Siaran tanpa `region_code` (`null`) dikirim ke topik FCM `updates_all` dan tampil di semua akun tanpa filter negara, namun di UI Android berlabel **Nasional**.

Rencana perbaikan:
- **Opsi A (Paling Simpel)**: Ubah label UI di Android dari `Nasional` menjadi **`Global`** / **`Umum`** agar sesuai dengan perilaku teknis `region_code: null`.
- **Opsi B (Filter Negara Nyata)**: Tambah `country_iso` opsional di `broadcasts` (mis. `ID`) jika ingin membedakan siaran khusus satu negara vs global.

## 2. Dukungan Multi-Bahasa (`id` & `en`) untuk Updates / Broadcasts

Tujuan:
- Pengguna berbahasa Inggris tidak menerima pengumuman berbahasa Indonesia.
- Saat pengguna mengganti bahasa di aplikasi (`id` ↔ `en`), riwayat Updates ikut menyesuaikan bahasa yang dipilih.
- Tetap kompatibel dengan klien `beta.14` dan sebelumnya.

Rencana perubahan:
1. **Database (`contracts/db/migrations/`)**:
   - Tambah kolom terjemahan opsional pada `broadcasts` (mis. `title_en`, `body_en`, atau kolom JSON `translations`) sehingga satu pengumuman dapat menyimpan versi `id` dan `en`.
   - Tambah kolom `locale` (default `'id'`) pada `user_profiles` untuk menyimpan preferensi bahasa terakhir perangkat.
2. **Server (`server/`)**:
   - `POST /api/v1/admin/broadcasts` & `deploy/scripts/broadcast.sh`: dukung input opsional `title_en` & `body_en`.
   - `GET /api/v1/broadcasts`: baca header `Accept-Language` (atau `user_profiles.locale`) dan kembalikan versi bahasa yang sesuai (fallback ke bahasa default bila terjemahan tidak tersedia).
   - `PUT /api/v1/users/locale` (atau ikut di `PUT /api/v1/users/location`): simpan `locale` pengguna.
   - FCM dispatch: kirim ke topik per bahasa (`updates_id`, `updates_en`) dengan payload bahasa masing-masing; tetap pertahankan `updates_all` untuk kompatibilitas klien `beta.14` hingga versi minimum dinaikkan.
3. **Android (`android/`)**:
   - Sinkronkan `locale` perangkat saat startup / ganti bahasa.
   - Subscribe ke topik FCM sesuai bahasa aktif (`updates_id` / `updates_en`), dan unsubscribe topik bahasa lain saat user mengganti bahasa.
   - Kirim `Accept-Language` saat memanggil `GET /api/v1/broadcasts` agar riwayat langsung ter-render sesuai bahasa aktif.

## 3. Perbaikan Discard Warning di Provision Wizard (`AddSensorState`)

Masalah saat ini (`beta.14`):
- Di `AddSensorState.exitLosesProgress`, langkah `WELCOME` dan `RATE_LIMIT` selalu mengembalikan `false`. Jika user sudah melakukan provisioning (`provisioned != null`) lalu menekan Back sampai ke `WELCOME` dan menekan Close, dialog langsung tertutup tanpa *discard warning* (padahal `reset()` membuang secret dan membatalkan registrasi node).

Rencana perbaikan:
- Pastikan `AddSensorState.exitLosesProgress` mengembalikan `true` whenever `provisioned != null` (atau `shouldRevokeOnExit` bernilai `true`), meskipun `currentStep` berada di `WELCOME` atau `RATE_LIMIT`.
- Tambah unit test pada `AddSensorViewModelTest` / `AddSensorState` untuk skenario `provisioned != null` + kembali ke `WELCOME` + tekan Close.
