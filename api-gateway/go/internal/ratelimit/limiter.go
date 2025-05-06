// Package ratelimit implements fixed-window rate limits shared across gateway replicas through
// Redis, with an in-process fallback so a Redis outage degrades to per-instance limits instead
// of failing open completely or rejecting all traffic.
package ratelimit

import (
	"context"
	"log/slog"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/nuke100pr/task-automation/api-gateway/internal/resp"
)

// Decision is the result of a rate-limit check.
type Decision struct {
	Allowed    bool
	Remaining  int
	RetryAfter time.Duration
}

// Limiter checks whether one more request identified by key is allowed within limit per window.
type Limiter interface {
	Allow(ctx context.Context, key string, limit int, window time.Duration) Decision
}

// INCR and PEXPIRE in one atomic script: the first hit of a window sets the expiry.
const incrScript = `local c = redis.call('INCR', KEYS[1])
if c == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
return c`

// Redis is a fixed-window limiter backed by Redis, falling back to Local on errors.
type Redis struct {
	client   *resp.Client
	fallback *Local
	now      func() time.Time
	degraded atomic.Bool
}

func NewRedis(client *resp.Client, fallback *Local) *Redis {
	return &Redis{client: client, fallback: fallback, now: time.Now}
}

func (r *Redis) Allow(ctx context.Context, key string, limit int, window time.Duration) Decision {
	now := r.now()
	slot := now.UnixMilli() / window.Milliseconds()
	redisKey := "rl:" + key + ":" + strconv.FormatInt(slot, 10)
	count, err := resp.Int(r.client.Do(ctx, "EVAL", incrScript, "1", redisKey, strconv.FormatInt(window.Milliseconds(), 10)))
	if err != nil {
		if !r.degraded.Swap(true) {
			slog.Warn("rate limiter: Redis unavailable, using per-instance limits", "err", err)
		}
		return r.fallback.Allow(ctx, key, limit, window)
	}
	if r.degraded.Swap(false) {
		slog.Info("rate limiter: Redis available again")
	}
	return decide(int(count), limit, now, slot, window)
}

func decide(count, limit int, now time.Time, slot int64, window time.Duration) Decision {
	windowEnd := time.UnixMilli((slot + 1) * window.Milliseconds())
	if count > limit {
		return Decision{Allowed: false, Remaining: 0, RetryAfter: windowEnd.Sub(now)}
	}
	return Decision{Allowed: true, Remaining: limit - count}
}

// Local is an in-memory fixed-window limiter (one instance only).
type Local struct {
	mu      sync.Mutex
	entries map[string]localEntry
	now     func() time.Time
	calls   int
}

type localEntry struct {
	slot  int64
	count int
}

func NewLocal() *Local {
	return &Local{entries: make(map[string]localEntry), now: time.Now}
}

func (l *Local) Allow(_ context.Context, key string, limit int, window time.Duration) Decision {
	now := l.now()
	slot := now.UnixMilli() / window.Milliseconds()
	k := key + "|" + strconv.FormatInt(window.Milliseconds(), 10)
	l.mu.Lock()
	e := l.entries[k]
	if e.slot != slot {
		e = localEntry{slot: slot}
	}
	e.count++
	l.entries[k] = e
	l.calls++
	if l.calls%10000 == 0 { // bound memory: forget keys whose window has passed
		for key, v := range l.entries {
			if v.slot != slot {
				delete(l.entries, key)
			}
		}
	}
	l.mu.Unlock()
	return decide(e.count, limit, now, slot, window)
}
