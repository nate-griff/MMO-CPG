package main

import (
	"context"
	"database/sql"
	"errors"
	"log"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/alexedwards/scs/sqlite3store"
	"github.com/alexedwards/scs/v2"
	"github.com/joho/godotenv"
	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/api"
	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/config"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
	"github.com/nate-griff/MMO-CPG/vault/internal/reconcile"
	"github.com/nate-griff/MMO-CPG/vault/web"
)

func main() {
	if err := godotenv.Load(); err != nil && !errors.Is(err, os.ErrNotExist) {
		log.Fatalf("loading .env: %v", err)
	}

	cfg, err := config.Load()
	if err != nil {
		log.Fatalf("config: %v", err)
	}

	sqlDB, err := sql.Open("sqlite", cfg.DBPath)
	if err != nil {
		log.Fatalf("opening database: %v", err)
	}
	defer sqlDB.Close()
	sqlDB.SetMaxOpenConns(1)
	if _, err := sqlDB.Exec("PRAGMA foreign_keys = ON;"); err != nil {
		log.Fatalf("enabling foreign keys: %v", err)
	}
	if err := migrations.Run(sqlDB); err != nil {
		log.Fatalf("running migrations: %v", err)
	}

	queries := db.New(sqlDB)

	sessions := scs.New()
	sessions.Store = sqlite3store.New(sqlDB)
	sessions.Lifetime = 24 * time.Hour
	sessions.Cookie.HttpOnly = true
	sessions.Cookie.SameSite = http.SameSiteLaxMode
	sessions.Cookie.Secure = strings.HasPrefix(cfg.BaseURL, "https://")

	oauthConfig := auth.NewDiscordOAuthConfig(cfg.DiscordClientID, cfg.DiscordClientSecret, cfg.BaseURL)
	authHandlers := auth.NewHandlers(oauthConfig, sessions, queries, sqlDB)

	router := api.NewRouter(api.Dependencies{
		Auth:          authHandlers,
		Sessions:      sessions,
		Queries:       queries,
		DB:            sqlDB,
		StaticHandler: api.NewStaticHandler(web.FS),
		AdminPort:     cfg.AdminPort,
	})

	adminRouter := api.NewAdminRouter(api.Dependencies{
		Sessions:       sessions,
		Queries:        queries,
		DB:             sqlDB,
		AdminAllowlist: cfg.AdminDiscordIDs,
		BaseURL:        cfg.BaseURL,
	})

	// The abandon sweeper shares sqlDB with both routers, so every sweep
	// transaction contends for the same single connection (SetMaxOpenConns(1))
	// the request handlers use - which is exactly what makes each sweep atomic
	// with respect to a concurrent heartbeat or reconcile.
	sweepCtx, cancelSweep := context.WithCancel(context.Background())
	defer cancelSweep()
	go reconcile.StartAbandonSweeper(sweepCtx, sqlDB, queries, 60*time.Second, 5*time.Minute)

	// Protocols opts into HTTP/2 over plain cleartext connections (h2c) on
	// top of the existing HTTP/1.1 support -- no TLS on this internal hop,
	// TLS terminates at an external reverse proxy by design. This is the
	// standard library's native h2c mechanism (Go 1.24+); it replaces the
	// older golang.org/x/net/http2/h2c.NewHandler wrapper approach, which is
	// now deprecated in favor of this. A connection that doesn't request
	// HTTP/2 is served as plain HTTP/1.1 exactly as before, so this is
	// strictly additive.
	h2cProtocols := new(http.Protocols)
	h2cProtocols.SetHTTP1(true)
	h2cProtocols.SetUnencryptedHTTP2(true)

	playerServer := &http.Server{Addr: ":" + cfg.Port, Handler: router, Protocols: h2cProtocols}
	adminServer := &http.Server{Addr: ":" + cfg.AdminPort, Handler: adminRouter, Protocols: h2cProtocols}

	errCh := make(chan error, 2)
	go func() {
		log.Printf("listening on :%s", cfg.Port)
		errCh <- playerServer.ListenAndServe()
	}()
	go func() {
		log.Printf("admin listening on :%s", cfg.AdminPort)
		errCh <- adminServer.ListenAndServe()
	}()
	log.Fatal(<-errCh)
}
