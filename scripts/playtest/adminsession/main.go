// Test-only: makes a signed-in dashboard session for the play test's player, so
// the admin routes can be exercised without Discord. The workflow copies this
// into the vault module to run it; it is never part of the vault build.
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
)

func main() {
	db, err := sql.Open("sqlite", os.Args[1]+"?_busy_timeout=5000")
	if err != nil {
		log.Fatal(err)
	}
	defer db.Close()
	sessions := scs.New()
	sessions.Store = sqlite3store.NewWithCleanupInterval(db, 0)
	ctx, err := sessions.Load(context.Background(), "")
	if err != nil {
		log.Fatal(err)
	}
	sessions.Put(ctx, auth.SessionKeyPlayerID, "playtest-player")
	token, _, err := sessions.Commit(ctx)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Print(token)
}
