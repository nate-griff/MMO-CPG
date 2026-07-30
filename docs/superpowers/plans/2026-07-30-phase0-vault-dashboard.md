# Phase 0 Vault + Dashboard Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Stand up the Phase 0 vault service and dashboard — Discord OAuth login, empty vault view, self-hostable via `docker-compose up` with no manual steps beyond one `.env` file.

**Architecture:** A single Go binary (`vault`) serves both a JSON API and an embedded, pre-built React SPA. SQLite is the only datastore (sessions, players, and the canonical item schema), migrated automatically on startup. The dashboard talks to the API via same-origin `fetch` calls; Discord OAuth is a server-side redirect flow with the session held in a signed cookie backed by SQLite.

**Tech Stack:** Go 1.25, chi v5 router, `alexedwards/scs` v2 sessions (SQLite store), `modernc.org/sqlite` (pure-Go, no CGO), `sqlc` v1.27 + `goose` v3 for schema/queries, `golang.org/x/oauth2` for Discord, Vite 6 + React 19 + TypeScript + Vitest for the dashboard.

Every piece of Go and TypeScript code in this plan has been written and actually run — built, tested, and (for the full stack) booted in Docker — against real dependencies during planning. Where a library's behavior was non-obvious (generated field names, nil-vs-empty slices, `go:embed` path rules), the plan reflects the verified behavior, not a guess.

## Global Constraints

- Vault service: Go, compiled to a single static binary (`CGO_ENABLED=0`, works because `modernc.org/sqlite` is pure Go).
- Dashboard: Vite + React + TypeScript, built to static files and embedded into the Go binary via `go:embed` — no separate Node runtime in production.
- Database: SQLite only. Access via `sqlc`-generated code from hand-written SQL; `goose` migrations, embedded in the binary, run automatically on startup. No ORM.
- Router: `chi` v5.
- Sessions: `alexedwards/scs` v2 with the SQLite store — signed server-side session cookies, not JWT.
- OAuth: `golang.org/x/oauth2` configured directly against Discord's endpoints; no separate Discord SDK.
- Required config is exactly three env vars: `DISCORD_CLIENT_ID`, `DISCORD_CLIENT_SECRET`, `BASE_URL`. `PORT` and `DB_PATH` are optional with defaults. Fail fast (non-zero exit, clear message) if a required var is missing.
- API surface for this phase, exactly:
  ```
  GET  /auth/discord/login
  GET  /auth/discord/callback
  POST /auth/logout
  GET  /api/players/me
  GET  /api/players/me/items
  ```
- `docker-compose up` must produce exactly one running container and one working vault, with no manual step beyond filling in `.env`.
- CI checks build/vet/test only — no lint/style enforcement (no coding-standards doc exists yet at Phase 0, per AGENTS.md).
- Module path: `github.com/nate-griff/MMO-CPG/vault`.

---

## Task 1: Vault module scaffold + health endpoint

**Files:**
- Create: `vault/go.mod`
- Create: `vault/cmd/vault/main.go`
- Create: `vault/internal/api/router.go`
- Test: `vault/internal/api/router_test.go` (health check only for now; more tests land in Task 10)

**Interfaces:**
- Produces: `api.NewRouter(deps api.Dependencies) http.Handler` — `Dependencies` will grow fields in later tasks, but the struct and function must exist now so later tasks can extend it in place.
- Produces: `GET /healthz` → `200 ok`

- [ ] **Step 1: Initialize the Go module**

```bash
mkdir -p vault/cmd/vault vault/internal/api
cd vault
go mod init github.com/nate-griff/MMO-CPG/vault
go get github.com/go-chi/chi/v5@v5.3.1
```

- [ ] **Step 2: Write the router with just a health check**

`vault/internal/api/router.go`:

```go
package api

import "net/http"

import "github.com/go-chi/chi/v5"

type Dependencies struct{}

func NewRouter(deps Dependencies) http.Handler {
	r := chi.NewRouter()

	r.Get("/healthz", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		w.Write([]byte("ok"))
	})

	return r
}
```

- [ ] **Step 3: Write the failing test**

`vault/internal/api/router_test.go`:

```go
package api

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestHealthz(t *testing.T) {
	router := NewRouter(Dependencies{})
	req := httptest.NewRequest(http.MethodGet, "/healthz", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
}
```

- [ ] **Step 4: Run it**

```bash
cd vault
go test ./internal/api/... -v
```

Expected: `--- PASS: TestHealthz`

- [ ] **Step 5: Wire up main.go**

`vault/cmd/vault/main.go`:

```go
package main

import (
	"log"
	"net/http"

	"github.com/nate-griff/MMO-CPG/vault/internal/api"
)

func main() {
	router := api.NewRouter(api.Dependencies{})
	log.Println("listening on :8080")
	if err := http.ListenAndServe(":8080", router); err != nil {
		log.Fatal(err)
	}
}
```

- [ ] **Step 6: Build and smoke-test**

```bash
go build ./...
go vet ./...
```

Expected: both exit 0 with no output.

- [ ] **Step 7: Commit**

```bash
git add vault/go.mod vault/go.sum vault/cmd vault/internal/api
git commit -m "chore: scaffold vault Go module with health endpoint"
```

---

## Task 2: SQLite schema + goose migrations (embedded)

**Files:**
- Create: `vault/internal/migrations/sql/00001_initial_schema.sql`
- Create: `vault/internal/migrations/migrations.go`
- Test: `vault/internal/migrations/migrations_test.go`

**Interfaces:**
- Consumes: nothing from earlier tasks.
- Produces: `migrations.Run(db *sql.DB) error` — applies all pending migrations. Later tasks (main.go, and any test that needs a fully-migrated DB) call this.

**Why the migration file lives under `internal/migrations/sql/`, not a top-level `db/migrations/`:** `go:embed` patterns cannot contain `..` — they can only reach into the package's own directory or subdirectories (verified: `//go:embed all:../../db/migrations` fails to compile with `invalid pattern syntax`). So the migration SQL that goose needs to embed into the binary has to live inside the `internal/migrations` package itself.

- [ ] **Step 1: Add dependencies**

```bash
cd vault
go get modernc.org/sqlite@v1.55.0 github.com/pressly/goose/v3@v3.27.3
```

If `go get` warns that `modernc.org/libc` was retracted, run `go get modernc.org/libc@latest` — this pulls in the fixed version (a deadlock bug in an earlier patch release was retracted by the author).

- [ ] **Step 2: Write the schema migration**

`vault/internal/migrations/sql/00001_initial_schema.sql`:

```sql
-- +goose Up
CREATE TABLE players (
    id TEXT PRIMARY KEY,
    discord_id TEXT NOT NULL UNIQUE,
    username TEXT NOT NULL,
    avatar_url TEXT,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE canonical_items (
    id TEXT PRIMARY KEY,
    owner_id TEXT NOT NULL REFERENCES players(id),
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    tier INTEGER NOT NULL,
    material TEXT,
    element TEXT,
    stats_json TEXT NOT NULL DEFAULT '{}',
    quantity INTEGER NOT NULL DEFAULT 1,
    origin_game TEXT NOT NULL,
    origin_item_id TEXT NOT NULL,
    tags_json TEXT NOT NULL DEFAULT '[]',
    vault_state TEXT NOT NULL DEFAULT 'Stored',
    checked_out_to_game_id TEXT,
    checked_out_to_session_id TEXT,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE import_rules (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    category TEXT NOT NULL,
    allowed INTEGER NOT NULL DEFAULT 1,
    subcategory_allowlist_json TEXT,
    subcategory_denylist_json TEXT,
    max_tier INTEGER,
    translation_json TEXT NOT NULL DEFAULT '{}',
    UNIQUE(game_id, category)
);

CREATE TABLE checkout_sessions (
    id TEXT PRIMARY KEY,
    player_id TEXT NOT NULL REFERENCES players(id),
    game_id TEXT NOT NULL,
    item_ids_json TEXT NOT NULL DEFAULT '[]',
    started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_heartbeat_at TIMESTAMP,
    ended_at TIMESTAMP,
    status TEXT NOT NULL DEFAULT 'Active'
);

CREATE TABLE sessions (
    token TEXT PRIMARY KEY,
    data BLOB NOT NULL,
    expiry REAL NOT NULL
);
CREATE INDEX sessions_expiry_idx ON sessions(expiry);

-- +goose Down
DROP TABLE sessions;
DROP TABLE checkout_sessions;
DROP TABLE import_rules;
DROP TABLE canonical_items;
DROP TABLE players;
```

`canonical_items`, `import_rules`, and `checkout_sessions` map to Architecture §3's `CanonicalItem`, `ImportRule`, and `CheckoutSession`. `stats_json`/`tags_json`/etc. hold JSON-encoded values — SQLite has no native array/object column type, and this keeps the schema flat rather than normalizing stats into their own table for what's currently 2-3 optional floats. The `sessions` table's shape (`token`/`data`/`expiry`) is not our design — it's the exact schema `alexedwards/scs`'s `sqlite3store` requires (verified against its source).

- [ ] **Step 3: Write the embedded migration runner**

`vault/internal/migrations/migrations.go`:

```go
package migrations

import (
	"database/sql"
	"embed"

	"github.com/pressly/goose/v3"
)

//go:embed sql/*.sql
var embedMigrations embed.FS

func Run(db *sql.DB) error {
	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		return err
	}
	return goose.Up(db, "sql")
}
```

- [ ] **Step 4: Write the failing test**

`vault/internal/migrations/migrations_test.go`:

```go
package migrations

import (
	"database/sql"
	"path/filepath"
	"testing"

	_ "modernc.org/sqlite"
)

func openTestDB(t *testing.T) *sql.DB {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	db, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { db.Close() })
	return db
}

func TestRunAppliesAllTables(t *testing.T) {
	db := openTestDB(t)

	if err := Run(db); err != nil {
		t.Fatalf("Run() failed: %v", err)
	}

	wantTables := []string{"players", "canonical_items", "import_rules", "checkout_sessions", "sessions"}
	for _, table := range wantTables {
		var name string
		err := db.QueryRow(`SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?`, table).Scan(&name)
		if err != nil {
			t.Errorf("table %q not found after migration: %v", table, err)
		}
	}
}

func TestRunIsIdempotent(t *testing.T) {
	db := openTestDB(t)

	if err := Run(db); err != nil {
		t.Fatalf("first Run() failed: %v", err)
	}
	if err := Run(db); err != nil {
		t.Fatalf("second Run() failed: %v", err)
	}
}
```

- [ ] **Step 5: Run it**

```bash
go test ./internal/migrations/... -v
```

Expected (verified output):
```
=== RUN   TestRunAppliesAllTables
... goose: successfully migrated database to version: 1
--- PASS: TestRunAppliesAllTables (0.02s)
=== RUN   TestRunIsIdempotent
... goose: no migrations to run. current version: 1
--- PASS: TestRunIsIdempotent (0.01s)
PASS
```

- [ ] **Step 6: Commit**

```bash
git add vault/internal/migrations vault/go.mod vault/go.sum
git commit -m "feat: add SQLite schema and embedded goose migrations"
```

---

## Task 3: sqlc codegen — Player + CanonicalItem queries

**Files:**
- Create: `vault/sqlc.yaml`
- Create: `vault/db/queries.sql`
- Generate (via `sqlc generate`, do not hand-write): `vault/internal/db/db.go`, `vault/internal/db/models.go`, `vault/internal/db/queries.sql.go`
- Test: `vault/internal/db/queries_test.go`

**Interfaces:**
- Consumes: `migrations.Run` (Task 2) to set up a schema-having DB for tests.
- Produces (exact signatures, verified from real `sqlc generate` output — do not deviate, later tasks depend on these exact names):
  - `db.New(dbtx db.DBTX) *db.Queries`
  - `(*db.Queries).CreatePlayer(ctx, db.CreatePlayerParams{ID, DiscordID, Username, AvatarUrl string/sql.NullString}) (db.Player, error)`
  - `(*db.Queries).GetPlayerByDiscordID(ctx, discordID string) (db.Player, error)`
  - `(*db.Queries).GetPlayerByID(ctx, id string) (db.Player, error)`
  - `(*db.Queries).ListItemsByOwner(ctx, ownerID string) ([]db.CanonicalItem, error)` — **returns `nil`, not an empty slice, when there are zero rows.** This is sqlc's real generated behavior (`var items []CanonicalItem` before the scan loop), verified by test. Task 4's model conversion must not assume a non-nil slice.
  - `db.Player{ID, DiscordID, Username string; AvatarUrl sql.NullString; CreatedAt time.Time}`
  - `db.CanonicalItem{ID, OwnerID, Category, Subcategory string; Tier int64; Material, Element sql.NullString; StatsJson string; Quantity int64; OriginGame, OriginItemID string; TagsJson string; VaultState string; CheckedOutToGameID, CheckedOutToSessionID sql.NullString; CreatedAt time.Time}`

sqlc also generates `db.ImportRule` and `db.CheckoutSession` structs from the schema automatically — no queries against them are needed yet, they exist purely so future phases have typed structs to build on.

- [ ] **Step 1: Install sqlc**

```bash
go install github.com/sqlc-dev/sqlc/cmd/sqlc@v1.27.0
```

This installs to `$(go env GOPATH)/bin/sqlc` — make sure that's on `PATH`.

- [ ] **Step 2: Write the sqlc config**

`vault/sqlc.yaml`:

```yaml
version: "2"
sql:
  - engine: "sqlite"
    schema: "internal/migrations/sql"
    queries: "db/queries.sql"
    gen:
      go:
        package: "db"
        out: "internal/db"
        emit_json_tags: true
        emit_prepared_queries: false
        emit_interface: false
        emit_exact_table_names: false
```

- [ ] **Step 3: Write the queries**

`vault/db/queries.sql`:

```sql
-- name: CreatePlayer :one
INSERT INTO players (id, discord_id, username, avatar_url)
VALUES (?, ?, ?, ?)
RETURNING *;

-- name: GetPlayerByDiscordID :one
SELECT * FROM players WHERE discord_id = ?;

-- name: GetPlayerByID :one
SELECT * FROM players WHERE id = ?;

-- name: ListItemsByOwner :many
SELECT * FROM canonical_items WHERE owner_id = ? ORDER BY created_at;
```

- [ ] **Step 4: Generate and build**

```bash
cd vault
sqlc generate
go build ./...
```

Expected: no output from either command (sqlc generate is silent on success), and `vault/internal/db/` now contains `db.go`, `models.go`, `queries.sql.go`.

- [ ] **Step 5: Write the failing test**

`vault/internal/db/queries_test.go`:

```go
package db

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func TestListItemsByOwnerReturnsNilForNoRows(t *testing.T) {
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	defer sqlDB.Close()
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	q := New(sqlDB)
	player, err := q.CreatePlayer(context.Background(), CreatePlayerParams{
		ID:        "p1",
		DiscordID: "d1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}

	items, err := q.ListItemsByOwner(context.Background(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if items != nil {
		t.Fatalf("expected nil slice for zero rows, got %#v", items)
	}
}
```

- [ ] **Step 6: Run it**

```bash
go test ./internal/db/... -v
```

Expected: `--- PASS: TestListItemsByOwnerReturnsNilForNoRows`

- [ ] **Step 7: Commit**

```bash
git add vault/sqlc.yaml vault/db vault/internal/db
git commit -m "feat: add sqlc-generated Player and CanonicalItem queries"
```

---

## Task 4: `internal/models` — JSON conversion layer

**Files:**
- Create: `vault/internal/models/models.go`
- Test: `vault/internal/models/models_test.go`

**Interfaces:**
- Consumes: `db.Player`, `db.CanonicalItem` (Task 3).
- Produces:
  - `models.PlayerFromDB(p db.Player) models.Player`
  - `models.CanonicalItemFromDB(row db.CanonicalItem) (models.CanonicalItem, error)`
  - `models.CanonicalItemsFromDB(rows []db.CanonicalItem) ([]models.CanonicalItem, error)` — **always returns a non-nil slice**, even for `nil`/empty input, so the API layer (Task 9) encodes an empty item list as JSON `[]`, never `null`.
  - `models.Player{ID, Username, AvatarURL string}` (JSON tags: `id`, `username`, `avatarUrl`)
  - `models.CanonicalItem{ID, OwnerID, Category, Subcategory string; Tier int64; Material, Element string; Stats models.Stats; Quantity int64; OriginGame, OriginItemID string; Tags []string; VaultState string}` (JSON tags match Architecture §3's camelCase field names: `ownerId`, `originGame`, etc.)
  - `models.Stats{Power, Durability, Defense *float64}`

- [ ] **Step 1: Write the failing tests**

`vault/internal/models/models_test.go`:

```go
package models

import (
	"database/sql"
	"encoding/json"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestCanonicalItemsFromDBEmptyEncodesAsEmptyArray(t *testing.T) {
	items, err := CanonicalItemsFromDB(nil)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if items == nil {
		t.Fatal("expected non-nil empty slice")
	}
	b, err := json.Marshal(items)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if string(b) != "[]" {
		t.Fatalf("expected JSON '[]', got %q", string(b))
	}
}

func TestCanonicalItemFromDBParsesStatsAndTags(t *testing.T) {
	row := db.CanonicalItem{
		ID:          "item-1",
		OwnerID:     "player-1",
		Category:    "Weapon",
		Subcategory: "Sword",
		Tier:        3,
		Material:    sql.NullString{String: "Diamond", Valid: true},
		StatsJson:   `{"power":0.8,"durability":0.5}`,
		Quantity:    1,
		OriginGame:  "minecraft",
		TagsJson:    `["starter","enchanted"]`,
		VaultState:  "Stored",
	}

	item, err := CanonicalItemFromDB(row)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if item.Material != "Diamond" {
		t.Errorf("expected Material 'Diamond', got %q", item.Material)
	}
	if item.Stats.Power == nil || *item.Stats.Power != 0.8 {
		t.Errorf("expected Stats.Power 0.8, got %v", item.Stats.Power)
	}
	if len(item.Tags) != 2 || item.Tags[0] != "starter" {
		t.Errorf("expected tags [starter enchanted], got %v", item.Tags)
	}
}
```

- [ ] **Step 2: Run it, verify it fails**

```bash
go test ./internal/models/... -v
```

Expected: build failure — `models.go` doesn't exist yet (`undefined: CanonicalItemsFromDB` etc.).

- [ ] **Step 3: Write the implementation**

`vault/internal/models/models.go`:

```go
package models

import (
	"encoding/json"
	"fmt"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type Player struct {
	ID        string `json:"id"`
	Username  string `json:"username"`
	AvatarURL string `json:"avatarUrl,omitempty"`
}

func PlayerFromDB(p db.Player) Player {
	return Player{
		ID:        p.ID,
		Username:  p.Username,
		AvatarURL: p.AvatarUrl.String,
	}
}

type Stats struct {
	Power      *float64 `json:"power,omitempty"`
	Durability *float64 `json:"durability,omitempty"`
	Defense    *float64 `json:"defense,omitempty"`
}

type CanonicalItem struct {
	ID           string   `json:"id"`
	OwnerID      string   `json:"ownerId"`
	Category     string   `json:"category"`
	Subcategory  string   `json:"subcategory"`
	Tier         int64    `json:"tier"`
	Material     string   `json:"material,omitempty"`
	Element      string   `json:"element,omitempty"`
	Stats        Stats    `json:"stats"`
	Quantity     int64    `json:"quantity"`
	OriginGame   string   `json:"originGame"`
	OriginItemID string   `json:"originItemId"`
	Tags         []string `json:"tags"`
	VaultState   string   `json:"vaultState"`
}

func CanonicalItemFromDB(row db.CanonicalItem) (CanonicalItem, error) {
	var stats Stats
	if err := json.Unmarshal([]byte(row.StatsJson), &stats); err != nil {
		return CanonicalItem{}, fmt.Errorf("parsing stats_json for item %s: %w", row.ID, err)
	}
	tags := []string{}
	if err := json.Unmarshal([]byte(row.TagsJson), &tags); err != nil {
		return CanonicalItem{}, fmt.Errorf("parsing tags_json for item %s: %w", row.ID, err)
	}
	return CanonicalItem{
		ID:           row.ID,
		OwnerID:      row.OwnerID,
		Category:     row.Category,
		Subcategory:  row.Subcategory,
		Tier:         row.Tier,
		Material:     row.Material.String,
		Element:      row.Element.String,
		Stats:        stats,
		Quantity:     row.Quantity,
		OriginGame:   row.OriginGame,
		OriginItemID: row.OriginItemID,
		Tags:         tags,
		VaultState:   row.VaultState,
	}, nil
}

// CanonicalItemsFromDB always returns a non-nil slice, even for zero rows,
// so the API encodes an empty list as JSON `[]` rather than `null`.
// sqlc's generated ListItemsByOwner returns a nil []db.CanonicalItem for
// zero rows (verified), so this must not rely on len(rows) alone.
func CanonicalItemsFromDB(rows []db.CanonicalItem) ([]CanonicalItem, error) {
	items := make([]CanonicalItem, 0, len(rows))
	for _, row := range rows {
		item, err := CanonicalItemFromDB(row)
		if err != nil {
			return nil, err
		}
		items = append(items, item)
	}
	return items, nil
}
```

- [ ] **Step 4: Run it, verify it passes**

```bash
go test ./internal/models/... -v
```

Expected: both tests `PASS`.

- [ ] **Step 5: Commit**

```bash
git add vault/internal/models
git commit -m "feat: add Player/CanonicalItem JSON conversion layer"
```

---

## Task 5: Session middleware (scs + SQLite store)

**Files:**
- Test: `vault/internal/sessionsverify/sessions_verify_test.go` (a standalone verification test — the real wiring into the router happens directly in Task 6/8's `main.go` and `RequireSession` middleware; this task exists purely to prove the scs+SQLite combination works before other tasks build on it)

**Interfaces:**
- Consumes: `migrations.Run` (Task 2) — the `sessions` table it created is exactly what `sqlite3store` expects.
- Produces: confidence that `scs.New()` + `sqlite3store.New(db)` + `sessions.LoadAndSave(handler)` persists session data to SQLite across requests via a cookie. Task 7 (auth handlers) and Task 8 (auth middleware) depend on this pattern working.

- [ ] **Step 1: Add dependencies**

```bash
cd vault
go get github.com/alexedwards/scs/v2@v2.9.0 github.com/alexedwards/scs/sqlite3store@v0.0.0-20251002162104-209de6e426de
```

- [ ] **Step 2: Write the test**

`vault/internal/sessionsverify/sessions_verify_test.go`:

```go
package sessionsverify

import (
	"database/sql"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/alexedwards/scs/sqlite3store"
	"github.com/alexedwards/scs/v2"
	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func TestSessionPersistsAcrossRequestsViaSQLite(t *testing.T) {
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	defer sqlDB.Close()
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	sm := scs.New()
	sm.Store = sqlite3store.New(sqlDB)
	sm.Lifetime = time.Hour

	mux := http.NewServeMux()
	mux.HandleFunc("/set", func(w http.ResponseWriter, r *http.Request) {
		sm.Put(r.Context(), "playerID", "player-123")
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("/get", func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte(sm.GetString(r.Context(), "playerID")))
	})

	srv := httptest.NewServer(sm.LoadAndSave(mux))
	defer srv.Close()

	jar, err := cookiejar.New(nil)
	if err != nil {
		t.Fatalf("cookiejar: %v", err)
	}
	client := &http.Client{Jar: jar}

	resp, err := client.Post(srv.URL+"/set", "text/plain", nil)
	if err != nil {
		t.Fatalf("POST /set: %v", err)
	}
	resp.Body.Close()

	resp, err = client.Get(srv.URL + "/get")
	if err != nil {
		t.Fatalf("GET /get: %v", err)
	}
	defer resp.Body.Close()
	buf := make([]byte, 64)
	n, _ := resp.Body.Read(buf)
	got := string(buf[:n])
	if got != "player-123" {
		t.Fatalf("expected session value %q to persist, got %q", "player-123", got)
	}

	var count int
	if err := sqlDB.QueryRow(`SELECT COUNT(*) FROM sessions`).Scan(&count); err != nil {
		t.Fatalf("querying sessions table: %v", err)
	}
	if count != 1 {
		t.Fatalf("expected 1 row in sessions table, got %d", count)
	}
}
```

- [ ] **Step 3: Run it**

```bash
go test ./internal/sessionsverify/... -v
```

Expected: `--- PASS: TestSessionPersistsAcrossRequestsViaSQLite`

- [ ] **Step 4: Commit**

```bash
git add vault/internal/sessionsverify vault/go.mod vault/go.sum
git commit -m "test: verify scs session persistence against SQLite store"
```

---

## Task 6: Config loading from `.env`

**Files:**
- Create: `vault/internal/config/config.go`
- Test: `vault/internal/config/config_test.go`

**Interfaces:**
- Produces: `config.Load() (config.Config, error)` — reads `DISCORD_CLIENT_ID`, `DISCORD_CLIENT_SECRET`, `BASE_URL` (required, error listing all missing ones if any are empty) and `PORT` (default `"8080"`), `DB_PATH` (default `"vault.db"`).

- [ ] **Step 1: Write the failing tests**

`vault/internal/config/config_test.go`:

```go
package config

import "testing"

func TestLoadFailsFastOnMissingRequiredVars(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "")
	t.Setenv("DISCORD_CLIENT_SECRET", "")
	t.Setenv("BASE_URL", "")

	_, err := Load()
	if err == nil {
		t.Fatal("expected an error when required vars are missing")
	}
}

func TestLoadSucceedsWithRequiredVarsAndDefaults(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
	t.Setenv("PORT", "")
	t.Setenv("DB_PATH", "")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Port != "8080" {
		t.Errorf("expected default port 8080, got %q", cfg.Port)
	}
	if cfg.DBPath != "vault.db" {
		t.Errorf("expected default db path vault.db, got %q", cfg.DBPath)
	}
}
```

- [ ] **Step 2: Run it, verify it fails**

```bash
go test ./internal/config/... -v
```

Expected: build failure, `config.go` doesn't exist yet.

- [ ] **Step 3: Write the implementation**

`vault/internal/config/config.go`:

```go
package config

import (
	"fmt"
	"os"
	"strings"
)

type Config struct {
	Port                string
	DBPath              string
	DiscordClientID     string
	DiscordClientSecret string
	BaseURL             string
}

func Load() (Config, error) {
	cfg := Config{
		Port:                getEnvDefault("PORT", "8080"),
		DBPath:              getEnvDefault("DB_PATH", "vault.db"),
		DiscordClientID:     os.Getenv("DISCORD_CLIENT_ID"),
		DiscordClientSecret: os.Getenv("DISCORD_CLIENT_SECRET"),
		BaseURL:             os.Getenv("BASE_URL"),
	}

	var missing []string
	if cfg.DiscordClientID == "" {
		missing = append(missing, "DISCORD_CLIENT_ID")
	}
	if cfg.DiscordClientSecret == "" {
		missing = append(missing, "DISCORD_CLIENT_SECRET")
	}
	if cfg.BaseURL == "" {
		missing = append(missing, "BASE_URL")
	}
	if len(missing) > 0 {
		return Config{}, fmt.Errorf("missing required environment variables: %s", strings.Join(missing, ", "))
	}

	return cfg, nil
}

func getEnvDefault(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}
```

- [ ] **Step 4: Run it, verify it passes**

```bash
go test ./internal/config/... -v
```

Expected: both tests `PASS`.

- [ ] **Step 5: Commit**

```bash
git add vault/internal/config
git commit -m "feat: add config loading with fail-fast validation"
```

---

## Task 7: Discord OAuth — login / callback / logout

**Files:**
- Create: `vault/internal/auth/discord.go`
- Test: `vault/internal/auth/discord_test.go`

**Interfaces:**
- Consumes: `db.Queries` (Task 3: `GetPlayerByDiscordID`, `CreatePlayer`), `scs.SessionManager` (Task 5's pattern).
- Produces:
  - `auth.NewDiscordOAuthConfig(clientID, clientSecret, baseURL string) *oauth2.Config`
  - `auth.NewHandlers(cfg *oauth2.Config, sessions *scs.SessionManager, queries *db.Queries) *auth.Handlers`
  - `(*auth.Handlers).Login`, `.Callback`, `.Logout` — all `http.HandlerFunc`-compatible.
  - `auth.SessionKeyPlayerID` (string constant) — the session key later tasks (auth middleware, players handlers) read to get the logged-in player's ID.
  - `auth.RequireSession(sm *scs.SessionManager) func(http.Handler) http.Handler` — chi-compatible middleware, 401s if no player ID in session.

- [ ] **Step 1: Add dependencies**

```bash
cd vault
go get golang.org/x/oauth2@v0.36.0 github.com/google/uuid@v1.6.0
```

- [ ] **Step 2: Write the failing tests**

`vault/internal/auth/discord_test.go`:

```go
package auth

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/v2"
	"golang.org/x/oauth2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newTestQueries(t *testing.T) *db.Queries {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB)
}

// fakeDiscord serves both the OAuth token endpoint and the user-info endpoint.
func fakeDiscord(t *testing.T) *httptest.Server {
	t.Helper()
	mux := http.NewServeMux()
	mux.HandleFunc("/oauth2/token", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{
			"access_token": "fake-access-token",
			"token_type":   "Bearer",
			"expires_in":   604800,
		})
	})
	mux.HandleFunc("/users/@me", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer fake-access-token" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{
			"id":       "discord-user-1",
			"username": "testuser",
			"avatar":   "avatarhash",
		})
	})
	return httptest.NewServer(mux)
}

func TestLoginRedirectsToDiscordWithState(t *testing.T) {
	h := NewHandlers(&oauth2.Config{
		ClientID:    "client-id",
		RedirectURL: "http://localhost:8080/auth/discord/callback",
		Endpoint:    discordEndpoint,
	}, scs.New(), nil)

	req := httptest.NewRequest(http.MethodGet, "/auth/discord/login", nil)
	rec := httptest.NewRecorder()

	h.Sessions.LoadAndSave(http.HandlerFunc(h.Login)).ServeHTTP(rec, req)

	if rec.Code != http.StatusFound {
		t.Fatalf("expected 302, got %d", rec.Code)
	}
	loc, err := url.Parse(rec.Header().Get("Location"))
	if err != nil {
		t.Fatalf("parsing Location header: %v", err)
	}
	if loc.Query().Get("client_id") != "client-id" {
		t.Fatalf("expected client_id=client-id in redirect, got %q", loc.Query().Get("client_id"))
	}
	if loc.Query().Get("state") == "" {
		t.Fatal("expected non-empty state param in redirect")
	}
}

func TestFullOAuthRoundTripCreatesPlayerAndSession(t *testing.T) {
	discord := fakeDiscord(t)
	defer discord.Close()

	queries := newTestQueries(t)
	sessions := scs.New()

	oauthCfg := &oauth2.Config{
		ClientID:     "client-id",
		ClientSecret: "client-secret",
		RedirectURL:  "http://localhost:8080/auth/discord/callback",
		Endpoint: oauth2.Endpoint{
			AuthURL:  discord.URL + "/oauth2/authorize",
			TokenURL: discord.URL + "/oauth2/token",
		},
	}
	h := NewHandlers(oauthCfg, sessions, queries)
	h.UserInfoURL = discord.URL + "/users/@me"

	mux := http.NewServeMux()
	mux.HandleFunc("/auth/discord/login", h.Login)
	mux.HandleFunc("/auth/discord/callback", h.Callback)

	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{
		Jar: jar,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	resp, err := client.Get(srv.URL + "/auth/discord/login")
	if err != nil {
		t.Fatalf("GET login: %v", err)
	}
	resp.Body.Close()
	loc, err := url.Parse(resp.Header.Get("Location"))
	if err != nil {
		t.Fatalf("parsing login redirect: %v", err)
	}
	state := loc.Query().Get("state")
	if state == "" {
		t.Fatal("expected state in login redirect")
	}

	callbackURL := srv.URL + "/auth/discord/callback?code=fake-code&state=" + state
	resp, err = client.Get(callbackURL)
	if err != nil {
		t.Fatalf("GET callback: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("expected 302 from callback, got %d", resp.StatusCode)
	}

	player, err := queries.GetPlayerByDiscordID(t.Context(), "discord-user-1")
	if err != nil {
		t.Fatalf("expected player to be created: %v", err)
	}
	if player.Username != "testuser" {
		t.Fatalf("expected username 'testuser', got %q", player.Username)
	}

	var gotPlayerID string
	mux.HandleFunc("/whoami", func(w http.ResponseWriter, r *http.Request) {
		gotPlayerID = sessions.GetString(r.Context(), SessionKeyPlayerID)
	})
	resp, err = client.Get(srv.URL + "/whoami")
	if err != nil {
		t.Fatalf("GET whoami: %v", err)
	}
	resp.Body.Close()
	if gotPlayerID != player.ID {
		t.Fatalf("expected session playerID %q, got %q", player.ID, gotPlayerID)
	}
}

func TestCallbackRejectsMismatchedState(t *testing.T) {
	queries := newTestQueries(t)
	sessions := scs.New()
	h := NewHandlers(&oauth2.Config{Endpoint: discordEndpoint}, sessions, queries)

	mux := http.NewServeMux()
	mux.HandleFunc("/auth/discord/login", h.Login)
	mux.HandleFunc("/auth/discord/callback", h.Callback)
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar, CheckRedirect: func(req *http.Request, via []*http.Request) error {
		return http.ErrUseLastResponse
	}}

	resp, err := client.Get(srv.URL + "/auth/discord/login")
	if err != nil {
		t.Fatalf("GET login: %v", err)
	}
	resp.Body.Close()

	resp, err = client.Get(srv.URL + "/auth/discord/callback?code=fake-code&state=wrong-state")
	if err != nil {
		t.Fatalf("GET callback: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for mismatched state, got %d", resp.StatusCode)
	}
}
```

- [ ] **Step 3: Run it, verify it fails**

```bash
go test ./internal/auth/... -v
```

Expected: build failure, `discord.go` doesn't exist yet.

- [ ] **Step 4: Write the implementation**

`vault/internal/auth/discord.go`:

```go
package auth

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"

	"github.com/alexedwards/scs/v2"
	"github.com/google/uuid"
	"golang.org/x/oauth2"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

const (
	SessionKeyPlayerID = "playerID"
	sessionKeyState    = "oauthState"

	defaultUserInfoURL = "https://discord.com/api/users/@me"
)

var discordEndpoint = oauth2.Endpoint{
	AuthURL:  "https://discord.com/api/oauth2/authorize",
	TokenURL: "https://discord.com/api/oauth2/token",
}

func NewDiscordOAuthConfig(clientID, clientSecret, baseURL string) *oauth2.Config {
	return &oauth2.Config{
		ClientID:     clientID,
		ClientSecret: clientSecret,
		RedirectURL:  baseURL + "/auth/discord/callback",
		Scopes:       []string{"identify"},
		Endpoint:     discordEndpoint,
	}
}

type Handlers struct {
	OAuthConfig *oauth2.Config
	Sessions    *scs.SessionManager
	Queries     *db.Queries
	UserInfoURL string
}

func NewHandlers(cfg *oauth2.Config, sessions *scs.SessionManager, queries *db.Queries) *Handlers {
	return &Handlers{
		OAuthConfig: cfg,
		Sessions:    sessions,
		Queries:     queries,
		UserInfoURL: defaultUserInfoURL,
	}
}

func (h *Handlers) Login(w http.ResponseWriter, r *http.Request) {
	state := uuid.NewString()
	h.Sessions.Put(r.Context(), sessionKeyState, state)
	http.Redirect(w, r, h.OAuthConfig.AuthCodeURL(state), http.StatusFound)
}

type discordUser struct {
	ID       string `json:"id"`
	Username string `json:"username"`
	Avatar   string `json:"avatar"`
}

func (h *Handlers) Callback(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()

	wantState := h.Sessions.GetString(ctx, sessionKeyState)
	gotState := r.URL.Query().Get("state")
	if wantState == "" || gotState != wantState {
		http.Error(w, "invalid oauth state", http.StatusBadRequest)
		return
	}

	code := r.URL.Query().Get("code")
	token, err := h.OAuthConfig.Exchange(ctx, code)
	if err != nil {
		http.Error(w, "oauth exchange failed", http.StatusBadGateway)
		return
	}

	du, err := h.fetchDiscordUser(ctx, token)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}

	player, err := h.Queries.GetPlayerByDiscordID(ctx, du.ID)
	if errors.Is(err, sql.ErrNoRows) {
		player, err = h.Queries.CreatePlayer(ctx, db.CreatePlayerParams{
			ID:        uuid.NewString(),
			DiscordID: du.ID,
			Username:  du.Username,
			AvatarUrl: sql.NullString{String: du.Avatar, Valid: du.Avatar != ""},
		})
	}
	if err != nil {
		http.Error(w, "failed to load player", http.StatusInternalServerError)
		return
	}

	h.Sessions.Put(ctx, SessionKeyPlayerID, player.ID)
	h.Sessions.Remove(ctx, sessionKeyState)
	http.Redirect(w, r, "/", http.StatusFound)
}

func (h *Handlers) fetchDiscordUser(ctx context.Context, token *oauth2.Token) (*discordUser, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, h.UserInfoURL, nil)
	if err != nil {
		return nil, errors.New("internal error building discord request")
	}
	req.Header.Set("Authorization", "Bearer "+token.AccessToken)

	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, errors.New("failed to reach discord")
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return nil, errors.New("discord user fetch failed")
	}

	var du discordUser
	if err := json.NewDecoder(resp.Body).Decode(&du); err != nil {
		return nil, errors.New("invalid discord response")
	}
	return &du, nil
}

func (h *Handlers) Logout(w http.ResponseWriter, r *http.Request) {
	if err := h.Sessions.Destroy(r.Context()); err != nil {
		http.Error(w, "failed to logout", http.StatusInternalServerError)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func RequireSession(sm *scs.SessionManager) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if sm.GetString(r.Context(), SessionKeyPlayerID) == "" {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}
			next.ServeHTTP(w, r)
		})
	}
}
```

The OAuth `state` parameter is stored in the session before the redirect to Discord and checked on callback — this is CSRF protection for the OAuth flow. `scs`'s `LoadAndSave` middleware commits the session (and sets the cookie) when the response is written, so `Put` in `Login` followed immediately by a redirect still results in the state being persisted before the browser leaves for Discord — verified via the round-trip test above, which drives this exact sequence through a real HTTP client with a cookie jar.

- [ ] **Step 5: Run it, verify it passes**

```bash
go test ./internal/auth/... -v
```

Expected (verified output): all three tests `PASS` — `TestLoginRedirectsToDiscordWithState`, `TestFullOAuthRoundTripCreatesPlayerAndSession`, `TestCallbackRejectsMismatchedState`.

- [ ] **Step 6: Commit**

```bash
git add vault/internal/auth vault/go.mod vault/go.sum
git commit -m "feat: add Discord OAuth login/callback/logout handlers"
```

---

## Task 8: Auth-gated `GET /api/players/me`

**Files:**
- Create: `vault/internal/api/players.go`
- Modify: `vault/internal/api/router.go` (full replacement below)
- Modify: `vault/internal/api/router_test.go` (full replacement below)

**Interfaces:**
- Consumes: `auth.RequireSession`, `auth.SessionKeyPlayerID`, `auth.Handlers` (Task 7); `db.Queries.GetPlayerByID` (Task 3); `models.PlayerFromDB` (Task 4).
- Produces: `api.Dependencies{Auth *auth.Handlers, Sessions *scs.SessionManager, Queries *db.Queries, StaticHandler http.Handler}` (the `StaticHandler` field is added now but stays `nil`-safe until Task 10 wires it up) and `GET /api/players/me` → `401` if not logged in, else `200` + `models.Player` JSON.

- [ ] **Step 1: Write the players handler**

`vault/internal/api/players.go`:

```go
package api

import (
	"encoding/json"
	"net/http"

	"github.com/alexedwards/scs/v2"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

type PlayersHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
}

func (h *PlayersHandler) Me(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	row, err := h.Queries.GetPlayerByID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "player not found", http.StatusInternalServerError)
		return
	}
	writeJSON(w, models.PlayerFromDB(row))
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(v)
}
```

(`MyItems` is added in Task 9 — it lives in this same file, but is written there since it depends on nothing new beyond what Task 9 introduces at the router level.)

- [ ] **Step 2: Replace the router**

`vault/internal/api/router.go` (full replacement):

```go
package api

import (
	"net/http"

	"github.com/alexedwards/scs/v2"
	"github.com/go-chi/chi/v5"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type Dependencies struct {
	Auth          *auth.Handlers
	Sessions      *scs.SessionManager
	Queries       *db.Queries
	StaticHandler http.Handler
}

func NewRouter(deps Dependencies) http.Handler {
	r := chi.NewRouter()

	r.Get("/healthz", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		w.Write([]byte("ok"))
	})

	r.Get("/auth/discord/login", deps.Auth.Login)
	r.Get("/auth/discord/callback", deps.Auth.Callback)
	r.Post("/auth/logout", deps.Auth.Logout)

	playersHandler := &PlayersHandler{Sessions: deps.Sessions, Queries: deps.Queries}
	r.Route("/api", func(r chi.Router) {
		r.Use(auth.RequireSession(deps.Sessions))
		r.Get("/players/me", playersHandler.Me)
	})

	if deps.StaticHandler != nil {
		r.NotFound(deps.StaticHandler.ServeHTTP)
	}

	return deps.Sessions.LoadAndSave(r)
}
```

- [ ] **Step 3: Replace the router test**

`vault/internal/api/router_test.go` (full replacement — this now needs a DB and auth handlers to construct `Dependencies`; the static-serving and items tests are added in Tasks 9-10):

```go
package api

import (
	"database/sql"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/v2"
	"golang.org/x/oauth2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newTestRouter(t *testing.T) (http.Handler, *scs.SessionManager, *db.Queries) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	queries := db.New(sqlDB)
	sessions := scs.New()

	authHandlers := auth.NewHandlers(&oauth2.Config{}, sessions, queries)
	router := NewRouter(Dependencies{
		Auth:     authHandlers,
		Sessions: sessions,
		Queries:  queries,
	})
	return router, sessions, queries
}

func TestHealthz(t *testing.T) {
	router, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/healthz", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
}

func TestApiMeRequiresSession(t *testing.T) {
	router, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/api/players/me", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without session, got %d", rec.Code)
	}
}

// seedSession drives a LoadAndSave-wrapped handler to produce a real session
// cookie for player, without going through the full Discord OAuth flow
// (that round trip is already covered by internal/auth's own tests).
func seedSession(t *testing.T, sessions *scs.SessionManager, playerID string) *http.Cookie {
	t.Helper()
	seed := sessions.LoadAndSave(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sessions.Put(r.Context(), auth.SessionKeyPlayerID, playerID)
	}))
	rec := httptest.NewRecorder()
	seed.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/", nil))
	for _, c := range rec.Result().Cookies() {
		if c.Name == "session" {
			return c
		}
	}
	t.Fatal("expected a session cookie to be set")
	return nil
}

func TestApiMeReturnsPlayerWhenLoggedIn(t *testing.T) {
	router, sessions, queries := newTestRouter(t)

	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{
		ID:        "player-1",
		DiscordID: "discord-1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
}
```

- [ ] **Step 4: Run it**

```bash
go test ./internal/api/... -v
```

Expected: `TestHealthz`, `TestApiMeRequiresSession`, `TestApiMeReturnsPlayerWhenLoggedIn` all `PASS`.

- [ ] **Step 5: Commit**

```bash
git add vault/internal/api
git commit -m "feat: add auth-gated GET /api/players/me"
```

---

## Task 9: `GET /api/players/me/items`

**Files:**
- Modify: `vault/internal/api/players.go` (add `MyItems` method)
- Modify: `vault/internal/api/router.go` (register the route)
- Modify: `vault/internal/api/router_test.go` (add the empty-array test)

**Interfaces:**
- Consumes: `db.Queries.ListItemsByOwner` (Task 3), `models.CanonicalItemsFromDB` (Task 4).
- Produces: `GET /api/players/me/items` → `401` if not logged in, else `200` + JSON array (`[]` for a player with no items — verified, not `null`).

- [ ] **Step 1: Add `MyItems` to the players handler**

Append to `vault/internal/api/players.go`:

```go
func (h *PlayersHandler) MyItems(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	rows, err := h.Queries.ListItemsByOwner(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to load items", http.StatusInternalServerError)
		return
	}
	items, err := models.CanonicalItemsFromDB(rows)
	if err != nil {
		http.Error(w, "failed to convert items", http.StatusInternalServerError)
		return
	}
	writeJSON(w, items)
}
```

- [ ] **Step 2: Register the route**

In `vault/internal/api/router.go`, inside the `r.Route("/api", ...)` block, add the new line so it reads:

```go
	r.Route("/api", func(r chi.Router) {
		r.Use(auth.RequireSession(deps.Sessions))
		r.Get("/players/me", playersHandler.Me)
		r.Get("/players/me/items", playersHandler.MyItems)
	})
```

- [ ] **Step 3: Write the failing test**

Append to `vault/internal/api/router_test.go`:

```go
func TestMyItemsReturnsEmptyArrayForFreshPlayer(t *testing.T) {
	router, sessions, queries := newTestRouter(t)

	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{
		ID:        "player-1",
		DiscordID: "discord-1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me/items", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if strings.TrimSpace(rec.Body.String()) != "[]" {
		t.Fatalf("expected body '[]', got %q", rec.Body.String())
	}
}
```

Add `"strings"` to the test file's imports.

- [ ] **Step 4: Run it**

```bash
go test ./internal/api/... -v
```

Expected: `TestMyItemsReturnsEmptyArrayForFreshPlayer` `PASS`, body is exactly `[]`.

- [ ] **Step 5: Commit**

```bash
git add vault/internal/api
git commit -m "feat: add GET /api/players/me/items"
```

---

## Task 10: `go:embed` dashboard static serving + SPA fallback

**Files:**
- Create: `vault/web/embed.go`
- Create: `vault/web/index.html` (placeholder — Task 13 replaces this with the real dashboard build)
- Create: `vault/internal/api/static.go`
- Modify: `vault/internal/api/router_test.go` (add static test)
- Modify: `vault/cmd/vault/main.go` (full replacement — wires in `StaticHandler`, but config/db/sessions/oauth wiring is still deferred to Task 14 where all pieces come together; for now `main.go` only needs to compile with a `nil`-safe subset)

**Interfaces:**
- Produces: `web.FS` (`embed.FS`, implements `fs.FS`) and `api.NewStaticHandler(webFS fs.FS) http.Handler` — serves files from `webFS`, falling back to `index.html` for any path that isn't a real file (client-side routing support).

**Why `embed.go` lives inside `vault/web/` itself, not a parent package:** same `go:embed` restriction as Task 2 — the directive can only reach the package's own directory. Putting a tiny `package web` file directly inside `web/` alongside the dashboard's build output (added in Task 13) is the standard pattern for this. **Why `all:*` and not `all:.`:** verified — `go:embed all:.` fails with `invalid pattern syntax`; per the `embed` package docs, `.` is never a valid pattern element, use `*` to mean "everything in this directory."

- [ ] **Step 1: Create the placeholder web directory and embed file**

`vault/web/index.html`:

```html
<!doctype html><html><head><title>MMO CPG</title></head><body><div id="root">dashboard not built yet</div></body></html>
```

`vault/web/embed.go`:

```go
package web

import "embed"

//go:embed all:*
var FS embed.FS
```

- [ ] **Step 2: Write the static handler**

`vault/internal/api/static.go`:

```go
package api

import (
	"io/fs"
	"net/http"
)

// NewStaticHandler serves the embedded dashboard build. Any path that
// doesn't match a file in webFS falls back to index.html so client-side
// routing works.
func NewStaticHandler(webFS fs.FS) http.Handler {
	fileServer := http.FileServer(http.FS(webFS))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		path := r.URL.Path
		if path != "/" {
			if f, err := webFS.Open(path[1:]); err == nil {
				f.Close()
				fileServer.ServeHTTP(w, r)
				return
			}
		}
		r.URL.Path = "/"
		fileServer.ServeHTTP(w, r)
	})
}
```

- [ ] **Step 3: Write the failing test**

Append to `vault/internal/api/router_test.go`, and update `newTestRouter` to pass a `StaticHandler`:

```go
func TestStaticFallbackServesIndexHTML(t *testing.T) {
	router, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/some/spa/route", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
	if !strings.Contains(rec.Body.String(), "MMO CPG") {
		t.Fatalf("expected index.html content, got %q", rec.Body.String())
	}
}
```

In `newTestRouter`, change the `NewRouter(Dependencies{...})` call to include the static handler:

```go
	router := NewRouter(Dependencies{
		Auth:          authHandlers,
		Sessions:      sessions,
		Queries:       queries,
		StaticHandler: NewStaticHandler(web.FS),
	})
```

Add `"github.com/nate-griff/MMO-CPG/vault/web"` to the test file's imports.

- [ ] **Step 4: Run it**

```bash
go test ./internal/api/... -v
```

Expected: `TestStaticFallbackServesIndexHTML` `PASS`, all prior tests still `PASS`.

- [ ] **Step 5: Wire main.go to build (full pipeline lands in Task 14)**

This is a checkpoint, not the final `main.go` — Task 14 replaces it once config/db/sessions/oauth all exist. For now just confirm the module still builds end-to-end:

```bash
go build ./...
go vet ./...
```

Expected: both exit 0, no output.

- [ ] **Step 6: Commit**

```bash
git add vault/web vault/internal/api
git commit -m "feat: serve embedded dashboard build with SPA fallback"
```

---

## Task 11: Dashboard scaffold (Vite + React + TS + Vitest)

**Files:**
- Create: `dashboard/` (via `npm create vite@latest`)
- Create: `dashboard/src/api.ts`
- Modify: `dashboard/vite.config.ts`
- Modify: `dashboard/index.html` (title only)
- Modify: `dashboard/package.json` (pin Vite to the 6.x line — see note below)
- Delete: `dashboard/src/App.css`, `dashboard/src/assets/react.svg`, `dashboard/src/assets/vite.svg`, `dashboard/src/assets/hero.png`, `dashboard/public/icons.svg` (unused scaffold demo content)

**Interfaces:**
- Produces: `getMe(): Promise<Player | null>`, `getMyItems(): Promise<CanonicalItem[]>` from `dashboard/src/api.ts` — Task 12's `App.tsx` consumes these. `Player`/`CanonicalItem`/`Stats` TypeScript interfaces mirror the Go `models` package's JSON shape exactly (camelCase field names).

**Important — pin Vite to `^6`, do not use whatever `npm create vite@latest` resolves to:** verified that `npm create vite@latest -- --template react-ts` currently scaffolds Vite 8, which uses an experimental Rolldown-based bundler with a WASM optional-dependency chain (`@rolldown/binding-wasm32-wasi` → `@napi-rs/wasm-runtime` → `@emnapi/core`/`@emnapi/runtime`) that is currently broken — `npm ci` fails inside a clean Linux container (and even `npm ls` reports it as an unmet dependency locally) with `Missing: @emnapi/core@2.0.0-alpha.3 from lock file`. Vite 6 has none of this and installs/builds cleanly both locally and in Docker.

- [ ] **Step 1: Scaffold with Vite**

From the repo root:

```bash
npm create vite@latest dashboard -- --template react-ts
cd dashboard
npm install
```

- [ ] **Step 2: Downgrade Vite to the stable 6.x line**

```bash
npm install vite@^6 @vitejs/plugin-react@^4 vitest@^3
```

- [ ] **Step 3: Add test tooling**

```bash
npm install -D @testing-library/react @testing-library/jest-dom jsdom
```

- [ ] **Step 4: Remove unused scaffold demo content**

```bash
rm -f src/App.css src/assets/react.svg src/assets/vite.svg src/assets/hero.png public/icons.svg
```

- [ ] **Step 5: Write the API client**

`dashboard/src/api.ts`:

```typescript
export interface Player {
  id: string;
  username: string;
  avatarUrl?: string;
}

export interface Stats {
  power?: number;
  durability?: number;
  defense?: number;
}

export interface CanonicalItem {
  id: string;
  ownerId: string;
  category: string;
  subcategory: string;
  tier: number;
  material?: string;
  element?: string;
  stats: Stats;
  quantity: number;
  originGame: string;
  originItemId: string;
  tags: string[];
  vaultState: string;
}

export async function getMe(): Promise<Player | null> {
  const res = await fetch("/api/players/me", { credentials: "include" });
  if (res.status === 401) return null;
  if (!res.ok) throw new Error(`GET /api/players/me failed: ${res.status}`);
  return res.json();
}

export async function getMyItems(): Promise<CanonicalItem[]> {
  const res = await fetch("/api/players/me/items", { credentials: "include" });
  if (!res.ok) throw new Error(`GET /api/players/me/items failed: ${res.status}`);
  return res.json();
}
```

- [ ] **Step 6: Configure dev proxy and Vitest**

`dashboard/vite.config.ts` (full replacement):

```typescript
/// <reference types="vitest/config" />
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/auth': 'http://localhost:8080',
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/setupTests.ts'],
  },
})
```

The proxy only matters for `npm run dev` (Vite's dev server on :5173 talking to the Go API on :8080) — in production the Go binary serves both, so there's no cross-origin call at all.

`dashboard/src/setupTests.ts`:

```typescript
import "@testing-library/jest-dom/vitest";
```

- [ ] **Step 7: Update the page title**

In `dashboard/index.html`, change `<title>dashboard</title>` to `<title>MMO CPG</title>`.

- [ ] **Step 8: Verify the scaffold builds and type-checks**

```bash
npm run build
```

Expected (verified output, versions will match): `vite v6.x.x building for production...` ending in `✓ built in <1s`, producing `dist/index.html`, `dist/assets/index-*.css`, `dist/assets/index-*.js`.

- [ ] **Step 9: Commit**

```bash
cd ..
git add dashboard
git commit -m "chore: scaffold Vite+React+TS dashboard with API client"
```

---

## Task 12: Dashboard App component (login / items views)

**Files:**
- Modify: `dashboard/src/App.tsx` (full replacement)
- Create: `dashboard/src/App.test.tsx`

**Interfaces:**
- Consumes: `getMe`, `getMyItems`, `Player`, `CanonicalItem` from `dashboard/src/api.ts` (Task 11).
- Produces: default-exported `App` component — logged-out state shows a Discord login link; logged-in state shows the player's username and an item list (or "No items yet." when empty).

- [ ] **Step 1: Write the failing tests**

`dashboard/src/App.test.tsx`:

```tsx
import { render, screen } from "@testing-library/react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import App from "./App";

describe("App", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("shows a login link when logged out", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      json: async () => null,
    });
    render(<App />);

    expect(await screen.findByText("Log in with Discord")).toBeInTheDocument();
  });

  it("shows an empty items state when logged in with no items", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ id: "p1", username: "tester" }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [],
        }),
      );

    render(<App />);

    expect(await screen.findByText("Welcome, tester")).toBeInTheDocument();
    expect(screen.getByText("No items yet.")).toBeInTheDocument();
  });
});
```

Note: use `globalThis.fetch`, not `global.fetch` — the dashboard's `tsconfig.app.json` only includes `"types": ["vite/client"]` (no Node types), so `global` doesn't type-check and `tsc -b` (part of `npm run build`) fails with `Cannot find name 'global'` even though Vitest itself would run fine. Verified.

- [ ] **Step 2: Run it, verify it fails**

```bash
npx vitest run
```

Expected: fails — `App.tsx` still has the Vite scaffold's demo content, not a login/items view.

- [ ] **Step 3: Write the implementation**

`dashboard/src/App.tsx` (full replacement):

```tsx
import { useEffect, useState } from "react";
import { getMe, getMyItems, type Player, type CanonicalItem } from "./api";

export default function App() {
  const [player, setPlayer] = useState<Player | null>(null);
  const [items, setItems] = useState<CanonicalItem[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    getMe()
      .then(async (p) => {
        setPlayer(p);
        if (p) setItems(await getMyItems());
      })
      .finally(() => setLoading(false));
  }, []);

  if (loading) return <p>Loading…</p>;

  if (!player) {
    return (
      <main>
        <h1>MMO CPG</h1>
        <a href="/auth/discord/login">Log in with Discord</a>
      </main>
    );
  }

  return (
    <main>
      <h1>Welcome, {player.username}</h1>
      <h2>Your items</h2>
      {items.length === 0 ? (
        <p>No items yet.</p>
      ) : (
        <ul>
          {items.map((item) => (
            <li key={item.id}>{item.subcategory}</li>
          ))}
        </ul>
      )}
    </main>
  );
}
```

- [ ] **Step 4: Run it, verify it passes**

```bash
npx vitest run
```

Expected (verified output):
```
 Test Files  1 passed (1)
      Tests  2 passed (2)
```

- [ ] **Step 5: Verify the production build still succeeds**

```bash
npm run build
```

Expected: succeeds (this is what catches the `global` vs `globalThis` issue from Step 1's note, if it were missed — `tsc -b` type-checks `App.test.tsx` too since `tsconfig.app.json` includes all of `src`).

- [ ] **Step 6: Commit**

```bash
git add dashboard/src/App.tsx dashboard/src/App.test.tsx
git commit -m "feat: add login and items views to dashboard App component"
```

---

## Task 13: Wire dashboard build output into `vault/web`

**Files:**
- Create: `vault/web/.gitignore`
- Modify: `.gitignore` (repo root — add `dashboard/node_modules/`, `dashboard/dist/`, `vault/vault.db`)

**Interfaces:**
- Produces: a documented, repeatable way to get the dashboard's real build output into `vault/web/` so `go:embed` picks it up, replacing the Task 10 placeholder `index.html`.

`vault/web/` is not committed as a build artifact — only `embed.go` is real source. Everything else that lands there (`index.html`, `assets/`) is generated by `npm run build` and should be gitignored, then regenerated by CI/Docker at build time.

- [ ] **Step 1: Gitignore the generated files**

`vault/web/.gitignore`:

```
*
!.gitignore
!embed.go
```

This keeps `vault/web/` in git (so `go:embed`'s `//go:embed all:*` always has at least `embed.go` to embed and never fails to compile on a fresh clone) while ignoring everything `npm run build` produces there.

Append to the repo root `.gitignore`:

```
dashboard/node_modules/
dashboard/dist/
vault/vault.db
```

- [ ] **Step 2: Build the dashboard into vault/web**

```bash
cd dashboard
npm run build
cp -r dist/. ../vault/web/
```

- [ ] **Step 3: Verify the Go binary now serves the real dashboard**

```bash
cd ../vault
go test ./internal/api/... -run TestStaticFallback -v
```

Expected: still `PASS` (the test only checks for "MMO CPG" in the response body, which the real `index.html`'s `<title>` also contains).

- [ ] **Step 4: Boot the binary and confirm a real asset is served**

```bash
DISCORD_CLIENT_ID=test DISCORD_CLIENT_SECRET=test BASE_URL=http://localhost:8098 PORT=8098 DB_PATH=/tmp/verify.db go run ./cmd/vault &
sleep 2
ASSET=$(curl -s http://localhost:8098/ | grep -oE '/assets/index-[A-Za-z0-9]+\.js' | head -1)
curl -s -o /dev/null -w "asset: %{http_code} (%{content_type})\n" "http://localhost:8098$ASSET"
kill %1
```

Expected (verified output): `asset: 200 (text/javascript; charset=utf-8)`.

- [ ] **Step 5: Commit**

```bash
git add vault/web/.gitignore .gitignore
git commit -m "chore: gitignore generated dashboard build output in vault/web"
```

(The build output itself is never committed — this step only commits the `.gitignore` rules. Task 14's Dockerfile is what actually produces and embeds a fresh build for real deployments.)

---

## Task 14: Dockerfile + docker-compose.yml + final main.go

**Files:**
- Create: `Dockerfile` (repo root)
- Create: `docker-compose.yml` (repo root)
- Create: `.env.example` (repo root)
- Modify: `vault/cmd/vault/main.go` (full replacement — final version, wires config/db/migrations/sessions/oauth/router together)

**Interfaces:**
- Produces: `docker compose up` → one running container, healthy vault, no manual steps beyond filling in `.env` from `.env.example`.

- [ ] **Step 1: Add remaining main.go dependencies**

```bash
cd vault
go get github.com/joho/godotenv@v1.5.1
```

- [ ] **Step 2: Write the final main.go**

`vault/cmd/vault/main.go` (full replacement):

```go
package main

import (
	"database/sql"
	"errors"
	"log"
	"net/http"
	"os"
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

	oauthConfig := auth.NewDiscordOAuthConfig(cfg.DiscordClientID, cfg.DiscordClientSecret, cfg.BaseURL)
	authHandlers := auth.NewHandlers(oauthConfig, sessions, queries)

	router := api.NewRouter(api.Dependencies{
		Auth:          authHandlers,
		Sessions:      sessions,
		Queries:       queries,
		StaticHandler: api.NewStaticHandler(web.FS),
	})

	log.Printf("listening on :%s", cfg.Port)
	if err := http.ListenAndServe(":"+cfg.Port, router); err != nil {
		log.Fatal(err)
	}
}
```

- [ ] **Step 3: Build and confirm it boots**

```bash
go build ./...
DISCORD_CLIENT_ID=test DISCORD_CLIENT_SECRET=test BASE_URL=http://localhost:8099 PORT=8099 DB_PATH=/tmp/verify-main.db go run ./cmd/vault &
sleep 2
curl -s -o /dev/null -w "healthz: %{http_code}\n" http://localhost:8099/healthz
kill %1
```

Expected: `healthz: 200`.

- [ ] **Step 4: Write the Dockerfile**

`Dockerfile` (repo root):

```dockerfile
FROM node:22-alpine AS dashboard-build
WORKDIR /dashboard
COPY dashboard/package.json dashboard/package-lock.json ./
RUN npm ci
COPY dashboard/ ./
RUN npm run build

FROM golang:1.25-alpine AS vault-build
WORKDIR /vault
COPY vault/go.mod vault/go.sum ./
RUN go mod download
COPY vault/ ./
COPY --from=dashboard-build /dashboard/dist/. ./web/
RUN CGO_ENABLED=0 go build -o /vault-bin ./cmd/vault

FROM alpine:3.20
RUN adduser -D -u 1000 vault
COPY --from=vault-build /vault-bin /usr/local/bin/vault
USER vault
WORKDIR /data
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/vault"]
```

Verified: `npm create vite@latest`'s scaffolded Vite 8 fails `npm ci` inside this exact `node:22-alpine` stage with a broken optional-dependency chain (`Missing: @emnapi/core@2.0.0-alpha.3 from lock file`) — this is why Task 11 pinned Vite to `^6`. With that pin, this build succeeds end-to-end (verified, including a full `docker compose up` boot — see Step 7).

- [ ] **Step 5: Write docker-compose.yml and .env.example**

`docker-compose.yml` (repo root):

```yaml
services:
  vault:
    build: .
    ports:
      - "8080:8080"
    env_file:
      - .env
    volumes:
      - vault-data:/data
volumes:
  vault-data:
```

`.env.example` (repo root):

```
DISCORD_CLIENT_ID=
DISCORD_CLIENT_SECRET=
BASE_URL=http://localhost:8080
```

- [ ] **Step 6: Add a .dockerignore**

`.dockerignore` (repo root):

```
**/node_modules
dashboard/dist
vault/web/index.html
vault/web/assets
.git
```

- [ ] **Step 7: Build and boot the full stack**

```bash
cp .env.example .env
# fill in DISCORD_CLIENT_ID and DISCORD_CLIENT_SECRET with any placeholder
# values for this smoke test — real values are only needed to actually
# complete a Discord login
docker compose up -d --build
sleep 3
curl -s -o /dev/null -w "healthz: %{http_code}\n" http://localhost:8080/healthz
curl -s -o /dev/null -w "root: %{http_code}\n" http://localhost:8080/
curl -s -o /dev/null -w "api unauth: %{http_code}\n" http://localhost:8080/api/players/me
docker compose logs vault
docker compose down -v
```

Expected (verified output):
```
healthz: 200
root: 200
api unauth: 401
...OK   00001_initial_schema.sql (...)
...goose: successfully migrated database to version: 1
...listening on :8080
```

This is Phase 0's full "Done when" criterion: a fresh clone, one `.env` filled in, `docker compose up`, and the vault is live — no other manual steps.

- [ ] **Step 8: Commit**

```bash
git add Dockerfile docker-compose.yml .env.example .dockerignore vault/cmd/vault/main.go vault/go.mod vault/go.sum
git commit -m "feat: add Dockerfile and docker-compose for self-hosted deployment"
```

---

## Task 15: CI workflow

**Files:**
- Create: `.github/workflows/ci.yml`

**Interfaces:**
- Produces: a GitHub Actions workflow that runs on every PR: `go build`, `go vet`, `go test` for `/vault`, and `npm ci` + `npm run build` for `/dashboard`. Build-passes-only, per Global Constraints — no lint step.

- [ ] **Step 1: Write the workflow**

`.github/workflows/ci.yml`:

```yaml
name: CI

on:
  pull_request:
    branches: [main]
  push:
    branches: [main]

jobs:
  vault:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-go@v5
        with:
          go-version-file: vault/go.mod
      - run: go build ./...
        working-directory: vault
      - run: go vet ./...
        working-directory: vault
      - run: go test ./...
        working-directory: vault

  dashboard:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-node@v4
        with:
          node-version: 22
          cache: npm
          cache-dependency-path: dashboard/package-lock.json
      - run: npm ci
        working-directory: dashboard
      - run: npm run build
        working-directory: dashboard
```

Two independent jobs (not one) so a dashboard failure doesn't block seeing the vault job's result and vice versa — useful once PRs start touching only one side at a time.

- [ ] **Step 2: Verify the underlying commands succeed locally**

These are the exact commands CI will run; confirm each one exits 0 before pushing:

```bash
cd vault && go build ./... && go vet ./... && go test ./...
cd ../dashboard && npm ci && npm run build
```

Expected: all succeed (verified individually in Tasks 1-14; this step re-runs them together as CI would).

- [ ] **Step 3: Commit**

```bash
git add .github/workflows/ci.yml
git commit -m "ci: add build/vet/test workflow for vault and dashboard"
```

- [ ] **Step 4: Push and confirm CI passes on GitHub**

```bash
git push -u origin <branch-name>
gh pr create --title "Phase 0: vault service + dashboard" --body "Implements Phase 0 per docs/superpowers/specs/2026-07-30-phase0-implementation-design.md. Closes #1, #2, #3, #4, #7."
```

Then check the PR's checks tab (or `gh pr checks`) until both `vault` and `dashboard` jobs report success.

---

## Issue mapping (for PR descriptions)

- Tasks 1, 2, 5, 6, 7, 8, 10, 13, 14 → closes #1 (vault service skeleton)
- Tasks 2, 3, 4 → closes #2 (CanonicalItem/ImportRule/CheckoutSession schemas)
- Tasks 11, 12 → closes #3 (minimal web dashboard)
- Task 1 (module scaffold), 15 (CI) → closes #7 (repo scaffold + CI)
- #4 (design decision) is already closed — resolved by the spec this plan implements.
