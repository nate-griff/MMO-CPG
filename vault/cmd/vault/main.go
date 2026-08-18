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

	errCh := make(chan error, 2)
	go func() {
		log.Printf("listening on :%s", cfg.Port)
		errCh <- http.ListenAndServe(":"+cfg.Port, router)
	}()
	go func() {
		log.Printf("admin listening on :%s", cfg.AdminPort)
		errCh <- http.ListenAndServe(":"+cfg.AdminPort, adminRouter)
	}()
	log.Fatal(<-errCh)
}
