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
		r.Get("/players/me/items", playersHandler.MyItems)
	})

	if deps.StaticHandler != nil {
		r.NotFound(deps.StaticHandler.ServeHTTP)
	}

	return deps.Sessions.LoadAndSave(r)
}
