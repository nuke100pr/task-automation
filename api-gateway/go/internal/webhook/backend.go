package webhook

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sync"
	"time"
)

// HookConfig is what the workflow service tells the gateway about a webhook token.
type HookConfig struct {
	WorkflowID    string `json:"workflowId"`
	WorkspaceID   string `json:"workspaceId"`
	Enabled       bool   `json:"enabled"`
	AuthMode      string `json:"authMode"`
	SigningSecret string `json:"signingSecret"`
}

// ErrUnknownHook means the backend does not know the token.
var ErrUnknownHook = errors.New("unknown webhook")

// Backend is the gateway's view of the workflow service.
type Backend interface {
	Config(ctx context.Context, token string) (HookConfig, error)
	Deliver(ctx context.Context, token, eventID, sourceIP string, body []byte) (status int, response []byte, err error)
}

// HTTPBackend talks to the Spring Boot service's /internal endpoints.
type HTTPBackend struct {
	BaseURL       string
	InternalToken string
	Client        *http.Client
}

func (b *HTTPBackend) Config(ctx context.Context, token string) (HookConfig, error) {
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, b.BaseURL+"/internal/webhooks/"+url.PathEscape(token), nil)
	req.Header.Set("X-Internal-Token", b.InternalToken)
	res, err := b.Client.Do(req)
	if err != nil {
		return HookConfig{}, err
	}
	defer res.Body.Close()
	if res.StatusCode == http.StatusNotFound {
		return HookConfig{}, ErrUnknownHook
	}
	if res.StatusCode != http.StatusOK {
		return HookConfig{}, fmt.Errorf("backend config lookup: HTTP %d", res.StatusCode)
	}
	var cfg HookConfig
	if err := json.NewDecoder(io.LimitReader(res.Body, 64<<10)).Decode(&cfg); err != nil {
		return HookConfig{}, err
	}
	return cfg, nil
}

func (b *HTTPBackend) Deliver(ctx context.Context, token, eventID, sourceIP string, body []byte) (int, []byte, error) {
	var lastErr error
	// One retry on transport errors only. Safe because the event id makes delivery idempotent.
	for attempt := 0; attempt < 2; attempt++ {
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost,
			b.BaseURL+"/internal/webhooks/"+url.PathEscape(token)+"/events", bytes.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-Internal-Token", b.InternalToken)
		req.Header.Set("X-Event-Id", eventID)
		req.Header.Set("X-Source-Ip", sourceIP)
		res, err := b.Client.Do(req)
		if err != nil {
			lastErr = err
			if ctx.Err() != nil {
				break
			}
			time.Sleep(100 * time.Millisecond)
			continue
		}
		out, _ := io.ReadAll(io.LimitReader(res.Body, 64<<10))
		res.Body.Close()
		return res.StatusCode, out, nil
	}
	return 0, nil, lastErr
}

// ConfigCache keeps hook configs in memory for a short time so a burst of deliveries does not
// hit the database for every request. Unknown tokens are cached too (negative caching), which
// blunts token-guessing traffic. Secrets are kept in process memory only, never in Redis.
type ConfigCache struct {
	backend Backend
	ttl     time.Duration
	now     func() time.Time

	mu      sync.Mutex
	entries map[string]cacheEntry
}

type cacheEntry struct {
	cfg     HookConfig
	err     error
	expires time.Time
}

func NewConfigCache(b Backend, ttl time.Duration) *ConfigCache {
	return &ConfigCache{backend: b, ttl: ttl, now: time.Now, entries: make(map[string]cacheEntry)}
}

func (c *ConfigCache) Get(ctx context.Context, token string) (HookConfig, error) {
	c.mu.Lock()
	if e, ok := c.entries[token]; ok && c.now().Before(e.expires) {
		c.mu.Unlock()
		return e.cfg, e.err
	}
	c.mu.Unlock()

	cfg, err := c.backend.Config(ctx, token)
	if err != nil && !errors.Is(err, ErrUnknownHook) {
		return cfg, err // transient: do not cache
	}
	c.mu.Lock()
	if len(c.entries) > 50_000 {
		c.entries = make(map[string]cacheEntry)
	}
	c.entries[token] = cacheEntry{cfg: cfg, err: err, expires: c.now().Add(c.ttl)}
	c.mu.Unlock()
	return cfg, err
}

// Invalidate drops a token, e.g. after the backend says the workflow was disabled.
func (c *ConfigCache) Invalidate(token string) {
	c.mu.Lock()
	delete(c.entries, token)
	c.mu.Unlock()
}
