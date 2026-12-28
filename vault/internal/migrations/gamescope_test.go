package migrations

import (
	"testing"

	"github.com/pressly/goose/v3"
)

// Links made before 00010 keep working as Minecraft links. Going back down
// keeps those and ends the ones the older schema cannot describe.
func TestMigrationGivesExistingLinksToMinecraft(t *testing.T) {
	db := openTestDB(t)
	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect: %v", err)
	}
	if err := goose.UpTo(db, "sql", 9); err != nil {
		t.Fatalf("UpTo(9): %v", err)
	}
	exec := func(query string) {
		t.Helper()
		if _, err := db.Exec(query); err != nil {
			t.Fatalf("%s: %v", query, err)
		}
	}
	exec(`INSERT INTO players (id, discord_id, username) VALUES ('p', 'd', 'u')`)
	exec(`INSERT INTO adapter_tokens (token_hash, player_id) VALUES ('old', 'p')`)
	exec(`INSERT INTO device_links (code, expires_at) VALUES ('old', CURRENT_TIMESTAMP)`)

	if err := goose.UpTo(db, "sql", 10); err != nil {
		t.Fatalf("UpTo(10): %v", err)
	}
	for _, table := range []string{"adapter_tokens", "device_links"} {
		var gameID string
		if err := db.QueryRow(`SELECT game_id FROM ` + table).Scan(&gameID); err != nil || gameID != "minecraft" {
			t.Errorf("%s.game_id = %q, %v; want minecraft", table, gameID, err)
		}
	}
	if _, err := db.Exec(`INSERT INTO adapter_tokens (token_hash, player_id, game_id) VALUES ('none', 'p', '')`); err == nil {
		t.Error("a token with an empty game was accepted")
	}

	exec(`INSERT INTO adapter_tokens (token_hash, player_id, game_id) VALUES ('other', 'p', 'stardew')`)
	exec(`INSERT INTO device_links (code, expires_at, game_id) VALUES ('other', CURRENT_TIMESTAMP, 'stardew')`)
	if err := goose.DownTo(db, "sql", 9); err != nil {
		t.Fatalf("DownTo(9): %v", err)
	}
	for _, query := range []string{`SELECT group_concat(token_hash) FROM adapter_tokens`, `SELECT group_concat(code) FROM device_links`} {
		var left string
		if err := db.QueryRow(query).Scan(&left); err != nil || left != "old" {
			t.Errorf("%s = %q, %v; want old", query, left, err)
		}
	}
}
