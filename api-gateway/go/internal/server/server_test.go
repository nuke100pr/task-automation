package server

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"testing"

	"github.com/nuke100pr/task-automation/api-gateway/internal/ratelimit"
)

func TestRoutingAndProxy(t *testing.T) {
	var seenPath, seenInternal string
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenPath = r.URL.Path
		seenInternal = r.Header.Get("X-Internal-Token")
		w.WriteHeader(http.StatusOK)
	}))
	defer backend.Close()
	u, _ := url.Parse(backend.URL)

	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "index.html"), []byte("<html>dashboard</html>"), 0o644)

	h := New(Options{
		BackendURL:  u,
		FrontendDir: dir,
		Webhooks:    http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusTeapot) }),
		Limiter:     ratelimit.NewLocal(),
		ClientIP:    ClientIPFunc(false),
		APIPerIP:    100,
		LoginPerIP:  2,
		MaxAPIBody:  1 << 20,
	})

	req := httptest.NewRequest(http.MethodGet, "/api/workflows?page=1", nil)
	req.Header.Set("X-Internal-Token", "forged")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, req)
	if w.Code != http.StatusOK || seenPath != "/workflows" {
		t.Fatalf("proxy: code %d, backend path %q", w.Code, seenPath)
	}
	if seenInternal != "" {
		t.Fatal("client-supplied X-Internal-Token must be stripped")
	}

	for _, p := range []string{"/api/internal/webhooks/x", "/api/actuator/env"} {
		w = httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest(http.MethodGet, p, nil))
		if w.Code != http.StatusNotFound {
			t.Errorf("%s must not be reachable, got %d", p, w.Code)
		}
	}

	codes := []int{}
	for i := 0; i < 3; i++ {
		w = httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/auth/login", nil))
		codes = append(codes, w.Code)
	}
	if codes[2] != http.StatusTooManyRequests {
		t.Fatalf("login should be limited to 2/min, got %v", codes)
	}

	w = httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/webhooks/abc", nil))
	if w.Code != http.StatusTeapot {
		t.Fatalf("webhook route: %d", w.Code)
	}

	w = httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/workflows/123", nil))
	if w.Code != http.StatusOK || w.Header().Get("Content-Security-Policy") == "" {
		t.Fatalf("SPA fallback: %d", w.Code)
	}
}

func TestClientIPIgnoresForwardedForUnlessTrusted(t *testing.T) {
	r := httptest.NewRequest(http.MethodGet, "/", nil)
	r.RemoteAddr = "198.51.100.4:5555"
	r.Header.Set("X-Forwarded-For", "1.2.3.4, 10.0.0.1")
	if got := ClientIPFunc(false)(r); got != "198.51.100.4" {
		t.Fatalf("untrusted: %s", got)
	}
	if got := ClientIPFunc(true)(r); got != "1.2.3.4" {
		t.Fatalf("trusted: %s", got)
	}
}
