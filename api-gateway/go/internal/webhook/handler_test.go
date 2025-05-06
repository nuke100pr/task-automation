package webhook

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/nuke100pr/task-automation/api-gateway/internal/ratelimit"
)

const testToken = "tok_abcdefghijklmnop"
const testSecret = "s3cret-signing-key"

type fakeBackend struct {
	mu         sync.Mutex
	cfg        HookConfig
	cfgErr     error
	cfgCalls   int
	deliveries []delivery
	status     int
}

type delivery struct {
	eventID string
	body    string
}

func (f *fakeBackend) Config(_ context.Context, token string) (HookConfig, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.cfgCalls++
	if token != testToken {
		return HookConfig{}, ErrUnknownHook
	}
	return f.cfg, f.cfgErr
}

func (f *fakeBackend) Deliver(_ context.Context, _, eventID, _ string, body []byte) (int, []byte, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.deliveries = append(f.deliveries, delivery{eventID, string(body)})
	status := f.status
	if status == 0 {
		status = http.StatusAccepted
	}
	return status, []byte(`{"status":"accepted","executionId":"exec-` + strconv.Itoa(len(f.deliveries)) + `"}`), nil
}

func newHandler(b *fakeBackend, now time.Time) *Handler {
	return &Handler{
		Configs:         NewConfigCache(b, time.Minute),
		Backend:         b,
		Dedupe:          NewMemoryDeduper(),
		Limiter:         ratelimit.NewLocal(),
		ClientIP:        func(*http.Request) string { return "203.0.113.7" },
		MaxPayloadBytes: 1024,
		SignatureMaxAge: 5 * time.Minute,
		DedupeTTL:       time.Hour,
		BackendTimeout:  time.Second,
		PerTokenLimit:   100,
		PerIPLimit:      100,
		Now:             func() time.Time { return now },
	}
}

func signedRequest(body string, ts time.Time, secret string) *http.Request {
	r := httptest.NewRequest(http.MethodPost, "/webhooks/"+testToken, strings.NewReader(body))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set(HeaderTimestamp, strconv.FormatInt(ts.Unix(), 10))
	r.Header.Set(HeaderSignature, Sign(secret, ts.Unix(), []byte(body)))
	return r
}

func decode(t *testing.T, w *httptest.ResponseRecorder) reply {
	t.Helper()
	var r reply
	if err := json.Unmarshal(w.Body.Bytes(), &r); err != nil {
		t.Fatalf("bad JSON %q: %v", w.Body.String(), err)
	}
	return r
}

func TestValidSignedDeliveryIsForwarded(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := &fakeBackend{cfg: HookConfig{Enabled: true, AuthMode: "HMAC", SigningSecret: testSecret}}
	h := newHandler(b, now)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, signedRequest(`{"email":"a@example.com"}`, now, testSecret))
	if w.Code != http.StatusAccepted {
		t.Fatalf("status = %d, body %s", w.Code, w.Body)
	}
	if got := decode(t, w); got.ExecutionID != "exec-1" || got.EventID == "" {
		t.Fatalf("unexpected reply %+v", got)
	}
	if len(b.deliveries) != 1 || b.deliveries[0].body != `{"email":"a@example.com"}` {
		t.Fatalf("deliveries = %+v", b.deliveries)
	}
}

func TestRejectsBadOrStaleSignatures(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := &fakeBackend{cfg: HookConfig{Enabled: true, AuthMode: "HMAC", SigningSecret: testSecret}}
	h := newHandler(b, now)

	for name, req := range map[string]*http.Request{
		"wrong secret": signedRequest(`{}`, now, "other"),
		"stale":        signedRequest(`{}`, now.Add(-10*time.Minute), testSecret),
		"unsigned":     httptest.NewRequest(http.MethodPost, "/webhooks/"+testToken, strings.NewReader(`{}`)),
	} {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		if w.Code != http.StatusUnauthorized {
			t.Errorf("%s: status = %d", name, w.Code)
		}
	}
	tampered := signedRequest(`{"amount":1}`, now, testSecret)
	tampered.Body = httptestBody(`{"amount":9999}`)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, tampered)
	if w.Code != http.StatusUnauthorized {
		t.Errorf("tampered body: status = %d", w.Code)
	}
	if len(b.deliveries) != 0 {
		t.Fatalf("nothing should reach the backend, got %d", len(b.deliveries))
	}
}

func TestGitHubSignatureAccepted(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := &fakeBackend{cfg: HookConfig{Enabled: true, AuthMode: "HMAC", SigningSecret: testSecret}}
	h := newHandler(b, now)
	body := `{"action":"opened"}`
	r := httptest.NewRequest(http.MethodPost, "/webhooks/"+testToken, strings.NewReader(body))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("X-GitHub-Delivery", "72d3162e-cc78-11e3-81ab-4c9367dc0958")
	r.Header.Set(HeaderGitHubSignature, githubSig(testSecret, body))
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != http.StatusAccepted {
		t.Fatalf("status = %d body %s", w.Code, w.Body)
	}
	if b.deliveries[0].eventID != "72d3162e-cc78-11e3-81ab-4c9367dc0958" {
		t.Fatalf("GitHub delivery id should become the event id, got %s", b.deliveries[0].eventID)
	}
}

func TestDuplicateDeliveryIsShortCircuited(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := &fakeBackend{cfg: HookConfig{Enabled: true, AuthMode: "TOKEN_ONLY"}}
	h := newHandler(b, now)
	send := func() *httptest.ResponseRecorder {
		r := httptest.NewRequest(http.MethodPost, "/webhooks/"+testToken, strings.NewReader(`{"n":1}`))
		r.Header.Set("Idempotency-Key", "order-42")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w
	}
	first, second := send(), send()
	if first.Code != http.StatusAccepted || second.Code != http.StatusOK {
		t.Fatalf("codes = %d, %d", first.Code, second.Code)
	}
	if got := decode(t, second); got.Status != "duplicate" || got.ExecutionID != "exec-1" {
		t.Fatalf("second reply = %+v", got)
	}
	if len(b.deliveries) != 1 {
		t.Fatalf("backend saw %d deliveries, want 1", len(b.deliveries))
	}
}

func TestFailedBackendDeliveryDoesNotPoisonRetry(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := &fakeBackend{cfg: HookConfig{Enabled: true, AuthMode: "TOKEN_ONLY"}, status: http.StatusInternalServerError}
	h := newHandler(b, now)
	send := func() int {
		r := httptest.NewRequest(http.MethodPost, "/webhooks/"+testToken, strings.NewReader(`{}`))
		r.Header.Set("Idempotency-Key", "k1")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w.Code
	}
	if code := send(); code != http.StatusServiceUnavailable {
		t.Fatalf("first = %d", code)
	}
	b.status = http.StatusAccepted
	if code := send(); code != http.StatusAccepted {
		t.Fatalf("retry after failure should be accepted, got %d", code)
	}
}

func TestFormBodiesBecomeJSON(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := &fakeBackend{cfg: HookConfig{Enabled: true, AuthMode: "TOKEN_ONLY"}}
	h := newHandler(b, now)
	r := httptest.NewRequest(http.MethodPost, "/webhooks/"+testToken, strings.NewReader("name=Asha&email=a%40x.com&tag=a&tag=b"))
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != http.StatusAccepted {
		t.Fatalf("status = %d", w.Code)
	}
	var got map[string]any
	if err := json.Unmarshal([]byte(b.deliveries[0].body), &got); err != nil {
		t.Fatal(err)
	}
	if got["email"] != "a@x.com" || len(got["tag"].([]any)) != 2 {
		t.Fatalf("form payload = %v", got)
	}
}

func TestLimitsAndValidation(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := &fakeBackend{cfg: HookConfig{Enabled: true, AuthMode: "TOKEN_ONLY"}}
	h := newHandler(b, now)

	cases := []struct {
		name   string
		path   string
		body   string
		ctype  string
		status int
	}{
		{"too large", "/webhooks/" + testToken, `{"x":"` + strings.Repeat("a", 2000) + `"}`, "application/json", http.StatusRequestEntityTooLarge},
		{"bad json", "/webhooks/" + testToken, `{nope`, "application/json", http.StatusUnsupportedMediaType},
		{"xml", "/webhooks/" + testToken, `<a/>`, "application/xml", http.StatusUnsupportedMediaType},
		{"malformed token", "/webhooks/short", `{}`, "application/json", http.StatusNotFound},
		{"unknown token", "/webhooks/zzzzzzzzzzzzzzzzzzzz", `{}`, "application/json", http.StatusNotFound},
	}
	for _, c := range cases {
		r := httptest.NewRequest(http.MethodPost, c.path, strings.NewReader(c.body))
		r.Header.Set("Content-Type", c.ctype)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != c.status {
			t.Errorf("%s: status = %d, want %d (%s)", c.name, w.Code, c.status, w.Body)
		}
	}

	h.PerTokenLimit = 3
	codes := []int{}
	for i := 0; i < 5; i++ {
		r := httptest.NewRequest(http.MethodPost, "/webhooks/"+testToken, strings.NewReader(`{}`))
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		codes = append(codes, w.Code)
	}
	// Earlier subtests already consumed some of this minute's budget for the token.
	if codes[len(codes)-1] != http.StatusTooManyRequests {
		t.Fatalf("expected rate limiting, got %v", codes)
	}
}

func TestDisabledWorkflowRejectedAfterAuth(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := &fakeBackend{cfg: HookConfig{Enabled: false, AuthMode: "HMAC", SigningSecret: testSecret}}
	h := newHandler(b, now)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, signedRequest(`{}`, now, "wrong"))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated callers must not learn the workflow state; got %d", w.Code)
	}
	w = httptest.NewRecorder()
	h.ServeHTTP(w, signedRequest(`{}`, now, testSecret))
	if w.Code != http.StatusConflict {
		t.Fatalf("status = %d", w.Code)
	}
}

func TestConfigCacheAvoidsRepeatedLookups(t *testing.T) {
	b := &fakeBackend{cfg: HookConfig{Enabled: true}}
	c := NewConfigCache(b, time.Minute)
	for i := 0; i < 5; i++ {
		_, _ = c.Get(context.Background(), testToken)
		_, _ = c.Get(context.Background(), "unknown-token-xxxxxxx")
	}
	if b.cfgCalls != 2 {
		t.Fatalf("backend config calls = %d, want 2 (one positive, one negative)", b.cfgCalls)
	}
}
