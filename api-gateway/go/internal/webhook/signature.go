package webhook

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Signature headers. The platform scheme signs "<timestamp>.<raw body>" so a captured request
// cannot be replayed after SignatureMaxAge. GitHub's scheme (body only) is accepted as well so
// repository webhooks can point straight at the platform.
const (
	HeaderSignature       = "X-TAP-Signature"
	HeaderTimestamp       = "X-TAP-Timestamp"
	HeaderGitHubSignature = "X-Hub-Signature-256"
)

var (
	ErrMissingSignature = errors.New("missing signature")
	ErrBadSignature     = errors.New("signature does not match")
	ErrStaleTimestamp   = errors.New("timestamp outside the allowed window")
)

// Sign returns the platform signature header value for body at time ts (used by clients and tests).
func Sign(secret string, ts int64, body []byte) string {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(strconv.FormatInt(ts, 10)))
	mac.Write([]byte("."))
	mac.Write(body)
	return "sha256=" + hex.EncodeToString(mac.Sum(nil))
}

// Verify checks the request signature against secret. It uses constant-time comparison.
func Verify(h http.Header, body []byte, secret string, now time.Time, maxAge time.Duration) error {
	if sig := h.Get(HeaderSignature); sig != "" {
		ts, err := strconv.ParseInt(h.Get(HeaderTimestamp), 10, 64)
		if err != nil {
			return ErrMissingSignature
		}
		age := now.Sub(time.Unix(ts, 0))
		if age > maxAge || age < -maxAge {
			return ErrStaleTimestamp
		}
		if !equal(sig, Sign(secret, ts, body)) {
			return ErrBadSignature
		}
		return nil
	}
	if sig := h.Get(HeaderGitHubSignature); sig != "" {
		mac := hmac.New(sha256.New, []byte(secret))
		mac.Write(body)
		if !equal(sig, "sha256="+hex.EncodeToString(mac.Sum(nil))) {
			return ErrBadSignature
		}
		return nil
	}
	return ErrMissingSignature
}

func equal(got, want string) bool {
	return hmac.Equal([]byte(strings.ToLower(strings.TrimSpace(got))), []byte(want))
}
