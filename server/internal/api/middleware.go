// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"context"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"time"
)

// ctxKey adalah tipe privat untuk key context (menghindari tabrakan).
type ctxKey int

const userIDKey ctxKey = iota

// UserIDFromContext mengambil user_id (sub JWT) yang di-set oleh AuthMiddleware.
func UserIDFromContext(ctx context.Context) (string, bool) {
	v, ok := ctx.Value(userIDKey).(string)
	return v, ok
}

var (
	errAuthHeaderMissing = errors.New("authorization header missing")
	errAuthSchemeInvalid = errors.New("authorization header not bearer")
)

func parseBearerSubject(r *http.Request, secret []byte, now time.Time) (string, error) {
	authz := r.Header.Get("Authorization")
	if authz == "" {
		return "", errAuthHeaderMissing
	}
	const prefix = "Bearer "
	if !strings.HasPrefix(authz, prefix) {
		return "", errAuthSchemeInvalid
	}
	token := strings.TrimSpace(authz[len(prefix):])
	claims, err := verifyHS256(token, secret, now)
	if err != nil {
		return "", err
	}
	return claims.Sub, nil
}

// AuthMiddleware memvalidasi header Authorization: Bearer <jwt> (HS256) dan
// menaruh user_id ke context. Tanpa/invalid token → 401 (life-safety: endpoint
// tidak boleh terbuka tanpa auth di produksi).
func AuthMiddleware(secret []byte, log *slog.Logger) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			sub, err := parseBearerSubject(r, secret, time.Now())
			if err != nil {
				if errors.Is(err, errAuthHeaderMissing) || errors.Is(err, errAuthSchemeInvalid) {
					writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "header Authorization Bearer diperlukan")
					return
				}
				log.Debug("jwt tidak valid", "err", err)
				writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "token tidak valid")
				return
			}
			ctx := context.WithValue(r.Context(), userIDKey, sub)
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
}

// OptionalAuthMiddleware dipakai endpoint publik-tapi-personalisasi (GET
// /api/v1/events): data gempa boleh dibaca tanpa akun, tetapi bila klien
// mengirim token yang valid, user_id-nya ditaruh ke context agar handler dapat
// memakai lokasi tersimpan sebagai acuan filter radius.
//
// Aturan sengaja tegas: TANPA header Authorization → diteruskan sebagai anonim;
// header ADA tetapi token invalid/kedaluwarsa → 401. Men-downgrade token rusak
// menjadi akses anonim akan menyembunyikan bug klien (mis. token kedaluwarsa
// yang tak pernah di-refresh) di belakang respons 200 yang tampak normal.
func OptionalAuthMiddleware(secret []byte, log *slog.Logger) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			sub, err := parseBearerSubject(r, secret, time.Now())
			if err != nil {
				if errors.Is(err, errAuthHeaderMissing) {
					next.ServeHTTP(w, r)
					return
				}
				if errors.Is(err, errAuthSchemeInvalid) {
					writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "header Authorization harus berskema Bearer")
					return
				}
				log.Debug("jwt opsional tidak valid", "err", err)
				writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "token tidak valid")
				return
			}
			ctx := context.WithValue(r.Context(), userIDKey, sub)
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
}

// RequestTimeoutMiddleware membungkus r.Context() dengan deadline terikat
// (ADR-0002 §3 / SRV-004) agar query Postgres/Redis pada handler HTTP tidak
// menahan slot pool tanpa batas. Koneksi panjang WebSocket (/ws atau Upgrade)
// dan /healthz (yang memakai batas probe 500 ms sendiri) dikecualikan.
func RequestTimeoutMiddleware(timeout time.Duration) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		if timeout <= 0 {
			return next
		}
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/ws" ||
				r.URL.Path == "/healthz" ||
				strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
				next.ServeHTTP(w, r)
				return
			}
			ctx, cancel := context.WithTimeout(r.Context(), timeout)
			defer cancel()
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
}

// TrustedProxyRealIP mengekstrak IP klien asli dari header proxy hanya ketika
// koneksi langsung berasal dari proxy privat/loopback (mis. Caddy di jaringan
// Docker). Koneksi langsung dari IP publik mengabaikan header proxy untuk
// mencegah spoofing IP pada rate-limiter.
func TrustedProxyRealIP(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if ip := extractTrustedClientIP(r); ip != "" {
			r.RemoteAddr = ip
		}
		next.ServeHTTP(w, r)
	})
}

func extractTrustedClientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	peer, err := netip.ParseAddr(strings.TrimSpace(host))
	if err != nil {
		return ""
	}
	// Hanya percaya header forwarded bila peer langsung adalah loopback/privat.
	if !peer.IsLoopback() && !peer.IsPrivate() {
		return ""
	}
	if cf := parseSingleIP(r.Header.Get("CF-Connecting-IP")); cf != "" {
		return cf
	}
	if xri := parseSingleIP(r.Header.Get("X-Real-IP")); xri != "" {
		return xri
	}
	if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
		parts := strings.Split(xff, ",")
		// Ambil IP paling kanan yang bukan alamat privat/loopback (ditambahkan
		// oleh proxy tepercaya paling dekat dengan klien).
		for i := len(parts) - 1; i >= 0; i-- {
			if candidate := parseSingleIP(parts[i]); candidate != "" {
				addr, perr := netip.ParseAddr(candidate)
				if perr == nil && !addr.IsLoopback() && !addr.IsPrivate() {
					return candidate
				}
			}
		}
		if first := parseSingleIP(parts[0]); first != "" {
			return first
		}
	}
	return ""
}

func parseSingleIP(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	addr, err := netip.ParseAddr(s)
	if err != nil {
		return ""
	}
	return addr.String()
}
