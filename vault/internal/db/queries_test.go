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
