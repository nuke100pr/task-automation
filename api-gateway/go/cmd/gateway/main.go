// Command gateway is the public entry point of the Task Automation Platform: webhook intake,
// API routing, rate limiting and static dashboard hosting.
package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/nuke100pr/task-automation/api-gateway/internal/config"
	"github.com/nuke100pr/task-automation/api-gateway/internal/ratelimit"
	"github.com/nuke100pr/task-automation/api-gateway/internal/resp"
	"github.com/nuke100pr/task-automation/api-gateway/internal/server"
	"github.com/nuke100pr/task-automation/api-gateway/internal/webhook"
)

func main() {
	slog.SetDefault(slog.New(slog.NewJSONHandler(os.Stdout, nil)))
	cfg, err := config.Load()
	if err != nil {
		slog.Error("configuration error", "err", err)
		os.Exit(1)
	}
	backendURL, err := url.Parse(cfg.BackendURL)
	if err != nil {
		slog.Error("BACKEND_URL is invalid", "err", err)
		os.Exit(1)
	}

	redis := resp.New(cfg.RedisAddr, cfg.RedisPassword, 32, 300*time.Millisecond)
	defer redis.Close()
	if _, err := redis.Do(context.Background(), "PING"); err != nil {
		slog.Warn("Redis not reachable at start-up; limits fall back to this instance", "err", err)
	}
	limiter := ratelimit.NewRedis(redis, ratelimit.NewLocal())
	clientIP := server.ClientIPFunc(cfg.TrustProxy)

	backendClient := &http.Client{
		Timeout: cfg.BackendTimeout,
		Transport: &http.Transport{
			MaxIdleConns:        200,
			MaxIdleConnsPerHost: 100,
			IdleConnTimeout:     90 * time.Second,
		},
	}
	backend := &webhook.HTTPBackend{BaseURL: cfg.BackendURL, InternalToken: cfg.InternalToken, Client: backendClient}

	hooks := &webhook.Handler{
		Configs:         webhook.NewConfigCache(backend, cfg.ConfigCacheTTL),
		Backend:         backend,
		Dedupe:          webhook.RedisDeduper{Client: redis},
		Limiter:         limiter,
		ClientIP:        clientIP,
		MaxPayloadBytes: cfg.MaxPayloadBytes,
		SignatureMaxAge: cfg.SignatureMaxAge,
		DedupeTTL:       cfg.DedupeTTL,
		BackendTimeout:  cfg.BackendTimeout,
		PerTokenLimit:   cfg.WebhookPerTokenPerMinute,
		PerIPLimit:      cfg.WebhookPerIPPerMinute,
		Now:             time.Now,
	}

	handler := server.New(server.Options{
		BackendURL:  backendURL,
		FrontendDir: cfg.FrontendDir,
		Webhooks:    hooks,
		Limiter:     limiter,
		ClientIP:    clientIP,
		APIPerIP:    cfg.APIPerIPPerMinute,
		LoginPerIP:  cfg.LoginPerIPPerMinute,
		MaxAPIBody:  1 << 20,
	})

	srv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           handler,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}

	go func() {
		slog.Info("gateway listening", "addr", cfg.ListenAddr, "backend", cfg.BackendURL)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			slog.Error("server failed", "err", err)
			os.Exit(1)
		}
	}()

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGINT, syscall.SIGTERM)
	<-stop
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	slog.Info("shutting down: finishing in-flight requests")
	_ = srv.Shutdown(ctx)
}
