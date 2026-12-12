# ADR-0005: Multi-Instance Scaling & Externalized State Design

- **Status:** Proposed (Deferred until traffic outgrows single-VPS capacity)
- **Tanggal:** 2026-12-12
- **Konteks keputusan:** Audit arsitektur & Tahap 4 (kesiapan skalabilitas horizontal).

## Konteks

Arsitektur QuakeAlert saat ini berjalan sebagai proses Go tunggal (`quakealert-server`) di satu VPS (`deploy/docker-compose.prod.yml`, batas total stack `4096m`). Desain single-instance ini menjaga jalur peringatan life-safety tetap berlatensi rendah (keputusan konsensus in-memory di bawah satu `sync.Mutex` tanpa round-trip jaringan di hot path).

Bila jumlah koneksi WebSocket klien (`maxWSClients = 10000` di `server/internal/dispatch/ws.go`) atau trafik REST melampaui kapasitas satu VPS, menjalankan >1 replika `server` tanpa externalized state akan menimbulkan tiga masalah:

1. **WebSocket fanout terpecah (`internal/dispatch/ws.go`):** `Hub.clients` hanya menyimpan koneksi lokal; pesan gempa, chat, atau broadcast yang dihasilkan replika A tidak terkirim ke klien yang terhubung ke replika B.
2. **Rate limiter burst per-instance (`internal/api/chat_burst.go`):** `chatIPBurst` dan `authIPBurst` memakai map in-memory lokal, sehingga batas efektif menjadi `N × limit` untuk `N` replika.
3. **Split-brain deteksi & konsensus (`internal/event/tracker.go`):** jika semua replika men-subscribe `sensor/+/trigger` secara paralel dengan state memori terpisah, replika berbeda dapat membentuk `event_id` yang berbeda, menerbitkan alert/FCM ganda, atau bersaing menulis `event_state_log`.

## Keputusan Desain (Saat Dibutuhkan)

### 1. WebSocket Fanout via Redis Pub/Sub
- Pertahankan koneksi WebSocket lokal di setiap `dispatch.Hub`, tetapi pisahkan *publish* dari *local delivery*:
  - Saat `Dispatcher` / `Broadcast` / `Chat` mengirim frame, publish payload JSON ke kanal Redis (`qa:ws:alerts`, `qa:ws:chat:<channel_id>`, `qa:ws:broadcast`).
  - Setiap replika menjalankan satu subscriber goroutine yang menerima pesan dari Redis lalu memanggil `Hub.broadcastLocal(...)` ke klien lokalnya.
  - Tetap gunakan *non-blocking send* ke `clientSendBuffer` dan putuskan slow client seperti saat ini.
  - Untuk deduplikasi FCM: hanya **leader** atau penerima event yang memegang tugas dispatch FCM (lihat §3), sedangkan semua replika dapat menyiarkan WebSocket lokal dari event Redis pub/sub yang sama.

### 2. Rate Limiter Burst Berbasis Redis
- Pindahkan `chatBurstLimiter` (`internal/api/chat_burst.go`) ke interface `RateLimiter` yang didukung skrip Lua atomik di Redis (`INCR` + `PEXPIRE` saat key baru, atau sliding-window ZSET).
- Pertahankan fallback `MemoryRateLimiter` / in-memory burst *hanya* jika `REDIS_URL` kosong (dev lokal), atau fail-open berbatas waktu (timeout 100–200 ms) agar gangguan Redis sesaat tidak memblokir login/chat darurat.

### 3. Konsensus & `event.Tracker` Tanpa Split-Brain
Karena konsensus seismik tidak boleh menunggu lock Redis pada setiap sampel, gunakan pola **Active-Standby Leader Election + Partitioned Ingest**:
- **Opsi yang dipilih — MQTT Shared Subscription / Single Active Writer (Leader Lease):**
  - Seluruh replika melayani HTTP REST & WebSocket (stateless + Redis pub/sub).
  - Hanya **1 replika leader** (ditentukan oleh Redis lease `SET qa:tracker:leader <instance_id> NX PX 10000` dengan perpanjangan heartbeat tiap 3s) yang mengaktifkan MQTT subscriber `ingest` + `event.Tracker` + `Dispatcher` FCM.
  - Saat failover (leader mati >10s): replika standby mengambil lease, memanggil `Tracker.Reconcile(ctx)` dari PostgreSQL (`earthquake_events`, `event_state_log`, `event_near_confirmed`), lalu mulai subscribe MQTT dan menjadi leader baru.
  - Keuntungan: `Tracker` tetap murni in-memory (latensi sub-milidetik, zero network I/O di bawah mutex), `Tracker.Reconcile` yang sudah ada langsung dipakai ulang untuk handoff failover, dan FCM tidak pernah terkirim ganda.

## Konsekuensi

- (+) Jalur REST dan WebSocket dapat di-scale horizontal di belakang reverse proxy / load balancer tanpa perubahan protokol klien Android maupun firmware ESP32.
- (+) Hot path `event.Tracker` tidak menambah latensi jaringan maupun risiko partial-failure pada deteksi gempa.
- (−) Membutuhkan Redis HA (Sentinel/managed Redis) bila SPOF ingin dihilangkan sepenuhnya, serta failover window ~10s pada jalur ingest jika node leader crash mendadak.
- (−) Selama trafik masih nyaman di satu VPS (saat ini <10.000 WS klien dan 1 broker Mosquitto), kompleksitas ini **sengaja tidak diaktifkan** agar keandalan single-node tetap maksimal.
