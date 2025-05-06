package ratelimit

import (
	"context"
	"os"
	"testing"
	"time"

	"github.com/nuke100pr/task-automation/api-gateway/internal/resp"
)

func TestLocalFixedWindow(t *testing.T) {
	l := NewLocal()
	now := time.Unix(1_800_000_010, 0)
	l.now = func() time.Time { return now }
	for i := 1; i <= 3; i++ {
		if d := l.Allow(context.Background(), "k", 3, time.Minute); !d.Allowed || d.Remaining != 3-i {
			t.Fatalf("request %d: %+v", i, d)
		}
	}
	d := l.Allow(context.Background(), "k", 3, time.Minute)
	if d.Allowed || d.RetryAfter <= 0 || d.RetryAfter > time.Minute {
		t.Fatalf("4th request should be limited: %+v", d)
	}
	if !l.Allow(context.Background(), "other", 3, time.Minute).Allowed {
		t.Fatal("keys must be independent")
	}
	now = now.Add(time.Minute)
	if !l.Allow(context.Background(), "k", 3, time.Minute).Allowed {
		t.Fatal("new window must reset the count")
	}
}

func TestRedisFallsBackWhenUnavailable(t *testing.T) {
	client := resp.New("127.0.0.1:1", "", 2, 50*time.Millisecond) // nothing listens on port 1
	r := NewRedis(client, NewLocal())
	if !r.Allow(context.Background(), "k", 1, time.Minute).Allowed {
		t.Fatal("first request should pass on the local fallback")
	}
	if r.Allow(context.Background(), "k", 1, time.Minute).Allowed {
		t.Fatal("fallback must still enforce the limit")
	}
}

// Runs against a real Redis when REDIS_ADDR is set (CI and docker compose).
func TestRedisSharedAcrossInstances(t *testing.T) {
	addr := os.Getenv("REDIS_ADDR")
	if addr == "" {
		t.Skip("REDIS_ADDR not set")
	}
	a := NewRedis(resp.New(addr, "", 4, time.Second), NewLocal())
	b := NewRedis(resp.New(addr, "", 4, time.Second), NewLocal())
	key := "test-" + time.Now().Format("150405.000000000")
	allowed := 0
	for i := 0; i < 10; i++ {
		limiter := a
		if i%2 == 1 {
			limiter = b
		}
		if limiter.Allow(context.Background(), key, 6, time.Minute).Allowed {
			allowed++
		}
	}
	if allowed != 6 {
		t.Fatalf("two gateway instances together allowed %d requests, want 6", allowed)
	}
}
