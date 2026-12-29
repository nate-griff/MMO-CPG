// Command testsession makes a dashboard session for an existing player of a
// throwaway vault, so black-box tests can call signed-in routes without Discord.
// It writes to the database file directly. Never run it on a real vault.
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
	if len(os.Args) != 3 {
		log.Fatal("usage: testsession <database file> <player id>")
	}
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
	sessions.Put(ctx, auth.SessionKeyPlayerID, os.Args[2])
	token, _, err := sessions.Commit(ctx)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Print(token)
}
