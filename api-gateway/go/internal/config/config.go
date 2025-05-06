// Package config reads gateway settings from the environment.
package config

import (
	"fmt"
	"os"
	"strconv"
	"time"
)

type Config struct {
	ListenAddr      string
	BackendURL      string
	InternalToken   string
	RedisAddr       string
	RedisPassword   string
	FrontendDir     string
	TrustProxy      bool
	MaxPayloadBytes int64
	SignatureMaxAge time.Duration
	DedupeTTL       time.Duration
	ConfigCacheTTL  time.Duration
	BackendTimeout  time.Duration

	WebhookPerTokenPerMinute int
	WebhookPerIPPerMinute    int
	APIPerIPPerMinute        int
	LoginPerIPPerMinute      int
}

func Load() (Config, error) {
	c := Config{
		ListenAddr:               env("LISTEN_ADDR", ":8000"),
		BackendURL:               env("BACKEND_URL", "http://localhost:8080"),
		InternalToken:            env("INTERNAL_TOKEN", "dev-internal-token"),
		RedisAddr:                env("REDIS_ADDR", "localhost:6379"),
		RedisPassword:            os.Getenv("REDIS_PASSWORD"),
		FrontendDir:              env("FRONTEND_DIR", "../../frontend"),
		TrustProxy:               env("TRUST_PROXY", "false") == "true",
		MaxPayloadBytes:          int64(envInt("MAX_PAYLOAD_BYTES", 256*1024)),
		SignatureMaxAge:          envDuration("SIGNATURE_MAX_AGE", 5*time.Minute),
		DedupeTTL:                envDuration("DEDUPE_TTL", 24*time.Hour),
		ConfigCacheTTL:           envDuration("CONFIG_CACHE_TTL", 30*time.Second),
		BackendTimeout:           envDuration("BACKEND_TIMEOUT", 5*time.Second),
		WebhookPerTokenPerMinute: envInt("RATE_WEBHOOK_PER_TOKEN", 120),
		WebhookPerIPPerMinute:    envInt("RATE_WEBHOOK_PER_IP", 240),
		APIPerIPPerMinute:        envInt("RATE_API_PER_IP", 600),
		LoginPerIPPerMinute:      envInt("RATE_LOGIN_PER_IP", 10),
	}
	if c.InternalToken == "" {
		return c, fmt.Errorf("INTERNAL_TOKEN must be set")
	}
	return c, nil
}

func env(key, def string) string {
	if v, ok := os.LookupEnv(key); ok && v != "" {
		return v
	}
	return def
}

func envInt(key string, def int) int {
	if v := os.Getenv(key); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return n
		}
	}
	return def
}

func envDuration(key string, def time.Duration) time.Duration {
	if v := os.Getenv(key); v != "" {
		if d, err := time.ParseDuration(v); err == nil {
			return d
		}
	}
	return def
}
