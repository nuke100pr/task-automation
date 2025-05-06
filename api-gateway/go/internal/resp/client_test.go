package resp

import (
	"bufio"
	"context"
	"errors"
	"os"
	"strings"
	"testing"
	"time"
)

func TestReadReplyTypes(t *testing.T) {
	cases := map[string]any{
		"+OK\r\n":                 "OK",
		":42\r\n":                 int64(42),
		"$5\r\nhello\r\n":         "hello",
		"*2\r\n:1\r\n$1\r\na\r\n": []any{int64(1), "a"},
	}
	for wire, want := range cases {
		got, err := readReply(bufio.NewReader(strings.NewReader(wire)))
		if err != nil {
			t.Fatalf("%q: %v", wire, err)
		}
		if gs, ok := got.([]any); ok {
			ws := want.([]any)
			if len(gs) != len(ws) || gs[0] != ws[0] || gs[1] != ws[1] {
				t.Fatalf("%q: got %v", wire, got)
			}
			continue
		}
		if got != want {
			t.Fatalf("%q: got %#v want %#v", wire, got, want)
		}
	}
	if _, err := readReply(bufio.NewReader(strings.NewReader("$-1\r\n"))); !errors.Is(err, ErrNil) {
		t.Fatalf("nil bulk: %v", err)
	}
	var re RedisError
	if _, err := readReply(bufio.NewReader(strings.NewReader("-ERR boom\r\n"))); !errors.As(err, &re) {
		t.Fatalf("error reply: %v", err)
	}
}

func TestAgainstRealRedis(t *testing.T) {
	addr := os.Getenv("REDIS_ADDR")
	if addr == "" {
		t.Skip("REDIS_ADDR not set")
	}
	c := New(addr, "", 2, time.Second)
	defer c.Close()
	ctx := context.Background()
	key := "resp-test-" + time.Now().Format("150405.000000")
	if _, err := c.Do(ctx, "SET", key, "v", "PX", "5000", "NX"); err != nil {
		t.Fatal(err)
	}
	if _, err := c.Do(ctx, "SET", key, "w", "PX", "5000", "NX"); !errors.Is(err, ErrNil) {
		t.Fatalf("second SET NX should return nil, got %v", err)
	}
	v, err := c.Do(ctx, "GET", key)
	if err != nil || v != "v" {
		t.Fatalf("GET = %v, %v", v, err)
	}
	if _, err := c.Do(ctx, "NOSUCHCOMMAND"); err == nil {
		t.Fatal("expected a server error")
	}
	if _, err := c.Do(ctx, "PING"); err != nil {
		t.Fatalf("connection must stay usable after an error reply: %v", err)
	}
}
