package webhook

import (
	"context"
	"errors"
	"strconv"
	"sync"
	"time"

	"github.com/nuke100pr/task-automation/api-gateway/internal/resp"
)

// Deduper remembers delivery ids that were already accepted, so a sender retrying the same
// delivery gets an immediate "duplicate" answer. It is an optimisation: the workflow service
// enforces uniqueness with a database constraint either way.
type Deduper interface {
	// Accepted reports the execution id stored for key, or "" if the key is unknown.
	Accepted(ctx context.Context, key string) (string, error)
	// Remember stores key → executionID for ttl. Called only after the backend accepted the event,
	// so a failed delivery never blocks the sender's retry.
	Remember(ctx context.Context, key, executionID string, ttl time.Duration) error
}

type RedisDeduper struct{ Client *resp.Client }

func (d RedisDeduper) Accepted(ctx context.Context, key string) (string, error) {
	v, err := d.Client.Do(ctx, "GET", "wh:seen:"+key)
	if errors.Is(err, resp.ErrNil) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	s, _ := v.(string)
	return s, nil
}

func (d RedisDeduper) Remember(ctx context.Context, key, executionID string, ttl time.Duration) error {
	_, err := d.Client.Do(ctx, "SET", "wh:seen:"+key, executionID, "PX", strconv.FormatInt(ttl.Milliseconds(), 10), "NX")
	if errors.Is(err, resp.ErrNil) {
		return nil
	}
	return err
}

// MemoryDeduper is used in tests and when Redis is not configured.
type MemoryDeduper struct {
	mu sync.Mutex
	m  map[string]memEntry
}

type memEntry struct {
	value   string
	expires time.Time
}

func NewMemoryDeduper() *MemoryDeduper { return &MemoryDeduper{m: make(map[string]memEntry)} }

func (d *MemoryDeduper) Accepted(_ context.Context, key string) (string, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	e, ok := d.m[key]
	if !ok || time.Now().After(e.expires) {
		return "", nil
	}
	return e.value, nil
}

func (d *MemoryDeduper) Remember(_ context.Context, key, executionID string, ttl time.Duration) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	if _, ok := d.m[key]; !ok {
		d.m[key] = memEntry{value: executionID, expires: time.Now().Add(ttl)}
	}
	return nil
}
