// Package server wires the gateway's routes and cross-cutting middleware.
//
//	/webhooks/{token}  public webhook intake (verified, rate limited, forwarded)
//	/api/...           reverse proxy to the workflow service, with /api stripped
//	/healthz           liveness
//	/                  the static dashboard
package server

import (
	"crypto/rand"
	"encoding/hex"
	"log/slog"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/nuke100pr/task-automation/api-gateway/internal/ratelimit"
)

type Options struct {
	BackendURL  *url.URL
	FrontendDir string
	Webhooks    http.Handler
	Limiter     ratelimit.Limiter
	ClientIP    func(*http.Request) string
	APIPerIP    int
	LoginPerIP  int
	MaxAPIBody  int64
}

func New(o Options) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/healthz", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"status":"ok"}`))
	})
	mux.Handle("/webhooks/", o.Webhooks)
	mux.Handle("/api/", apiProxy(o))
	mux.Handle("/", staticFiles(o.FrontendDir))
	return recoverer(requestID(securityHeaders(logRequests(mux))))
}

// apiProxy forwards the REST API to the workflow service.
func apiProxy(o Options) http.Handler {
	proxy := &httputil.ReverseProxy{
		Rewrite: func(pr *httputil.ProxyRequest) {
			pr.SetURL(o.BackendURL)
			pr.Out.URL.Path = strings.TrimPrefix(pr.In.URL.Path, "/api")
			pr.Out.URL.RawPath = ""
			pr.Out.Header.Del("X-Internal-Token") // never let a client speak for the gateway
			pr.Out.Header.Set("X-Forwarded-For", o.ClientIP(pr.In))
			pr.Out.Header.Set("X-Request-Id", pr.In.Header.Get("X-Request-Id"))
		},
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			slog.Error("backend unavailable", "err", err, "path", r.URL.Path)
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusBadGateway)
			_, _ = w.Write([]byte(`{"error":{"code":"backend_unavailable","message":"The service is temporarily unavailable"}}`))
		},
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		path := strings.TrimPrefix(r.URL.Path, "/api")
		if strings.HasPrefix(path, "/internal") || (strings.HasPrefix(path, "/actuator") && path != "/actuator/health") {
			http.NotFound(w, r)
			return
		}
		ip := o.ClientIP(r)
		limit, key := o.APIPerIP, "api:"+ip
		if path == "/auth/login" || path == "/auth/register" {
			limit, key = o.LoginPerIP, "login:"+ip
		}
		if limit > 0 {
			d := o.Limiter.Allow(r.Context(), key, limit, time.Minute)
			if !d.Allowed {
				w.Header().Set("Retry-After", strconv.Itoa(int(d.RetryAfter.Seconds())+1))
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(http.StatusTooManyRequests)
				_, _ = w.Write([]byte(`{"error":{"code":"rate_limited","message":"Too many requests"}}`))
				return
			}
			w.Header().Set("X-RateLimit-Remaining", strconv.Itoa(d.Remaining))
		}
		r.Body = http.MaxBytesReader(w, r.Body, o.MaxAPIBody)
		proxy.ServeHTTP(w, r)
	})
}

// staticFiles serves the dashboard and falls back to index.html for client-side routes.
func staticFiles(dir string) http.Handler {
	fs := http.FileServer(http.Dir(dir))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		clean := filepath.Clean("/" + r.URL.Path)
		if _, err := os.Stat(filepath.Join(dir, clean)); err != nil {
			r.URL.Path = "/"
		}
		fs.ServeHTTP(w, r)
	})
}

// ClientIPFunc returns the caller's address. X-Forwarded-For is honoured only behind a trusted proxy,
// otherwise any client could choose its own rate-limit bucket.
func ClientIPFunc(trustProxy bool) func(*http.Request) string {
	return func(r *http.Request) string {
		if trustProxy {
			if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
				return strings.TrimSpace(strings.Split(xff, ",")[0])
			}
		}
		host, _, err := net.SplitHostPort(r.RemoteAddr)
		if err != nil {
			return r.RemoteAddr
		}
		return host
	}
}

// ---- middleware -----------------------------------------------------------

func requestID(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		id := r.Header.Get("X-Request-Id")
		if id == "" || len(id) > 64 {
			var b [8]byte
			_, _ = rand.Read(b[:])
			id = hex.EncodeToString(b[:])
			r.Header.Set("X-Request-Id", id)
		}
		w.Header().Set("X-Request-Id", id)
		next.ServeHTTP(w, r)
	})
}

func securityHeaders(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("X-Frame-Options", "DENY")
		h.Set("Referrer-Policy", "no-referrer")
		if !strings.HasPrefix(r.URL.Path, "/api/") && !strings.HasPrefix(r.URL.Path, "/webhooks/") {
			h.Set("Content-Security-Policy", "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' data:; frame-ancestors 'none'")
		}
		next.ServeHTTP(w, r)
	})
}

type statusRecorder struct {
	http.ResponseWriter
	status int
}

func (s *statusRecorder) WriteHeader(code int) {
	s.status = code
	s.ResponseWriter.WriteHeader(code)
}

func logRequests(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(rec, r)
		if r.URL.Path == "/healthz" {
			return
		}
		path := r.URL.Path
		if strings.HasPrefix(path, "/webhooks/") {
			path = "/webhooks/{token}" // tokens are credentials: keep them out of logs
		}
		slog.Info("request", "method", r.Method, "path", path, "status", rec.status,
			"ms", time.Since(start).Milliseconds(), "id", w.Header().Get("X-Request-Id"))
	})
}

func recoverer(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if v := recover(); v != nil {
				if v == http.ErrAbortHandler {
					panic(v)
				}
				slog.Error("panic", "value", v, "path", r.URL.Path)
				http.Error(w, "internal error", http.StatusInternalServerError)
			}
		}()
		next.ServeHTTP(w, r)
	})
}
