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
