// Package webhook receives public webhook deliveries, verifies them and hands them to the
// workflow service. It never runs a workflow itself: it acknowledges as soon as the run is
// persisted, and the workflow executes asynchronously behind RabbitMQ.
package webhook

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"mime"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/nuke100pr/task-automation/api-gateway/internal/ratelimit"
)

var tokenPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{16,64}$`)
var deliveryIDPattern = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,128}$`)

type Handler struct {
	Configs         *ConfigCache
	Backend         Backend
	Dedupe          Deduper
	Limiter         ratelimit.Limiter
	ClientIP        func(*http.Request) string
	MaxPayloadBytes int64
	SignatureMaxAge time.Duration
	DedupeTTL       time.Duration
	BackendTimeout  time.Duration
	PerTokenLimit   int
	PerIPLimit      int
	Now             func() time.Time
}

type reply struct {
	Status      string `json:"status"`
	EventID     string `json:"eventId,omitempty"`
	ExecutionID string `json:"executionId,omitempty"`
	Error       string `json:"error,omitempty"`
}

// ServeHTTP handles POST /webhooks/{token}.
func (h *Handler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		writeJSON(w, http.StatusMethodNotAllowed, reply{Status: "error", Error: "use POST"})
		return
	}
	token := strings.TrimPrefix(r.URL.Path, "/webhooks/")
	if !tokenPattern.MatchString(token) {
		writeJSON(w, http.StatusNotFound, reply{Status: "error", Error: "unknown webhook"})
		return
	}
	ip := h.ClientIP(r)

	// 1. Rate limits: per source IP, then per webhook.
	if !h.allow(w, r, "wh-ip:"+ip, h.PerIPLimit) || !h.allow(w, r, "wh-tok:"+token, h.PerTokenLimit) {
		return
	}

	// 2. Size limit and body read. Signatures are computed over the exact raw bytes.
	r.Body = http.MaxBytesReader(w, r.Body, h.MaxPayloadBytes)
	raw, err := io.ReadAll(r.Body)
	if err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			writeJSON(w, http.StatusRequestEntityTooLarge, reply{Status: "error",
				Error: "payload larger than " + strconv.FormatInt(h.MaxPayloadBytes, 10) + " bytes"})
			return
		}
		writeJSON(w, http.StatusBadRequest, reply{Status: "error", Error: "could not read body"})
		return
	}

	// 3. Which workflow is this?
	cfg, err := h.Configs.Get(r.Context(), token)
	if errors.Is(err, ErrUnknownHook) {
		writeJSON(w, http.StatusNotFound, reply{Status: "error", Error: "unknown webhook"})
		return
	}
	if err != nil {
		slog.Error("webhook config lookup failed", "err", err)
		writeJSON(w, http.StatusServiceUnavailable, reply{Status: "error", Error: "temporarily unavailable, retry later"})
		return
	}

	// 4. Authentication.
	if cfg.AuthMode != "TOKEN_ONLY" {
		if err := Verify(r.Header, raw, cfg.SigningSecret, h.Now(), h.SignatureMaxAge); err != nil {
			writeJSON(w, http.StatusUnauthorized, reply{Status: "error", Error: err.Error()})
			return
		}
	}
	if !cfg.Enabled {
		writeJSON(w, http.StatusConflict, reply{Status: "error", Error: "workflow is disabled"})
		return
	}

	// 5. Normalise the body to a JSON document.
	payload, err := normalise(r.Header.Get("Content-Type"), raw)
	if err != nil {
		writeJSON(w, http.StatusUnsupportedMediaType, reply{Status: "error", Error: err.Error()})
		return
	}

	// 6. Event identity: the sender's delivery id if it gave one, otherwise a fresh id.
	eventID, fromSender := deliveryID(r.Header)
	dedupeKey := token + ":" + eventID
	if fromSender {
		if execID, err := h.Dedupe.Accepted(r.Context(), dedupeKey); err == nil && execID != "" {
			writeJSON(w, http.StatusOK, reply{Status: "duplicate", EventID: eventID, ExecutionID: execID})
			return
		}
	}

	// 7. Hand over to the workflow engine.
	ctx, cancel := contextWithTimeout(r, h.BackendTimeout)
	defer cancel()
	status, body, err := h.Backend.Deliver(ctx, token, eventID, ip, payload)
	if err != nil {
		slog.Error("webhook delivery to backend failed", "err", err, "event", eventID)
		writeJSON(w, http.StatusServiceUnavailable, reply{Status: "error", EventID: eventID,
			Error: "temporarily unavailable; retrying with the same Idempotency-Key is safe"})
		return
	}
	var backendReply reply
	_ = json.Unmarshal(body, &backendReply)
	switch {
	case status == http.StatusAccepted || status == http.StatusOK:
		if fromSender && backendReply.ExecutionID != "" {
			if err := h.Dedupe.Remember(r.Context(), dedupeKey, backendReply.ExecutionID, h.DedupeTTL); err != nil {
				slog.Warn("could not record delivery id", "err", err)
			}
		}
		writeJSON(w, status, reply{Status: backendReply.Status, EventID: eventID, ExecutionID: backendReply.ExecutionID})
	case status == http.StatusConflict:
		h.Configs.Invalidate(token)
		writeJSON(w, http.StatusConflict, reply{Status: "error", EventID: eventID, Error: "workflow is disabled"})
	case status == http.StatusNotFound:
		h.Configs.Invalidate(token)
		writeJSON(w, http.StatusNotFound, reply{Status: "error", Error: "unknown webhook"})
	case status == http.StatusTooManyRequests:
		writeJSON(w, http.StatusTooManyRequests, reply{Status: "error", EventID: eventID, Error: "workspace usage limit reached"})
	case status == http.StatusRequestEntityTooLarge:
		writeJSON(w, status, reply{Status: "error", Error: "payload too large"})
	default:
		slog.Error("unexpected backend status", "status", status, "event", eventID)
		writeJSON(w, http.StatusServiceUnavailable, reply{Status: "error", EventID: eventID, Error: "temporarily unavailable"})
	}
}

func (h *Handler) allow(w http.ResponseWriter, r *http.Request, key string, limit int) bool {
	if limit <= 0 {
		return true
	}
	d := h.Limiter.Allow(r.Context(), key, limit, time.Minute)
	if d.Allowed {
		return true
	}
	w.Header().Set("Retry-After", strconv.Itoa(int(d.RetryAfter.Seconds())+1))
	writeJSON(w, http.StatusTooManyRequests, reply{Status: "error", Error: "rate limit exceeded"})
	return false
}

// normalise converts JSON, HTML-form and empty bodies into one JSON object or value.
func normalise(contentType string, raw []byte) ([]byte, error) {
	if len(strings.TrimSpace(string(raw))) == 0 {
		return []byte("{}"), nil
	}
	mediaType, _, _ := mime.ParseMediaType(contentType)
	switch mediaType {
	case "application/json", "":
		if !json.Valid(raw) {
			return nil, errors.New("body is not valid JSON")
		}
		return raw, nil
	case "application/x-www-form-urlencoded":
		values, err := url.ParseQuery(string(raw))
		if err != nil {
			return nil, errors.New("form body could not be parsed")
		}
		out := make(map[string]any, len(values))
		for k, v := range values {
			if len(v) == 1 {
				out[k] = v[0]
			} else {
				out[k] = v
			}
		}
		return json.Marshal(out)
	default:
		if strings.HasSuffix(mediaType, "+json") && json.Valid(raw) {
			return raw, nil
		}
		return nil, errors.New("unsupported content type " + mediaType + "; send JSON or a form")
	}
}

// deliveryID picks the sender's own delivery identifier so retries de-duplicate.
func deliveryID(h http.Header) (string, bool) {
	for _, name := range []string{"Idempotency-Key", "X-GitHub-Delivery", "X-Request-Id", "X-Delivery-Id"} {
		if v := strings.TrimSpace(h.Get(name)); v != "" && deliveryIDPattern.MatchString(v) {
			return v, true
		}
	}
	var b [16]byte
	_, _ = rand.Read(b[:])
	return "gw-" + hex.EncodeToString(b[:]), false
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
