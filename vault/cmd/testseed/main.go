// Command testseed prepares a throwaway vault for the dedicated-server test in
// CI: a player with coins, a dashboard session for them (no Discord needed) and
// a registered game server. It prints the session token and the server's id and
// secret, one per line. It writes to the database file directly, so it needs the
// same access as the vault itself. Never run it on a real vault.
package main

import (
	"context"
	"database/sql"
	"fmt"
	"log"
	"os"

	"github.com/alexedwards/scs/sqlite3store"
	"github.com/alexedwards/scs/v2"
	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

const playerID = "test-player"

func main() {
	if len(os.Args) != 2 {
		log.Fatal("usage: testseed <database file of a throwaway vault that has started once>")
	}
	if err := seed(os.Args[1]); err != nil {
		log.Fatal(err)
	}
}

func seed(path string) error {
	ctx := context.Background()
	sqlDB, err := sql.Open("sqlite", path+"?_busy_timeout=5000&_foreign_keys=on")
	if err != nil {
		return err
	}
	defer sqlDB.Close()

	var players int
	if err := sqlDB.QueryRowContext(ctx, "SELECT COUNT(*) FROM players").Scan(&players); err != nil {
		return err
	}
	if players != 0 {
		return fmt.Errorf("%s already has players, so it is not a new test vault", path)
	}
	for _, statement := range []string{
		"INSERT INTO players (id, discord_id, username) VALUES (?, 'test', 'test')",
		"INSERT OR REPLACE INTO wallets (player_id, balance) VALUES (?, 1000000)",
		"INSERT OR REPLACE INTO vault_capacities (player_id, slots) VALUES (?, 25)",
	} {
		if _, err := sqlDB.ExecContext(ctx, statement, playerID); err != nil {
			return err
		}
	}

	secret, hash, err := auth.GenerateAdapterToken()
	if err != nil {
		return err
	}
	server, err := db.New(sqlDB).CreateGameServer(ctx, db.CreateGameServerParams{
		ID: "test-server", Name: "Test server", GameID: "minecraft", SecretHash: hash,
	})
	if err != nil {
		return err
	}

	sessions := scs.New()
	sessions.Store = sqlite3store.NewWithCleanupInterval(sqlDB, 0)
	sessionCtx, err := sessions.Load(ctx, "")
	if err != nil {
		return err
	}
	sessions.Put(sessionCtx, auth.SessionKeyPlayerID, playerID)
	token, _, err := sessions.Commit(sessionCtx)
	if err != nil {
		return err
	}
	fmt.Println(token)
	fmt.Println(server.ID)
	fmt.Println(secret)
	return nil
}
