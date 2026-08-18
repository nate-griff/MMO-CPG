package api

import (
	"net/http"
	"strings"

	"github.com/go-chi/cors"
)

// newAdminCORS builds the CORS middleware for the admin router.
//
// The admin SPA is embedded in and served by the player-facing listener at
// the vault's own public origin (cfg.BaseURL). NewAdminRouter, however,
// answers on a second listener (ADMIN_PORT) -- a different origin from a
// browser's point of view even though it's the same host. A fetch() from
// the SPA to this router is therefore cross-origin and needs an explicit
// CORS policy, or the browser blocks the response before any JS ever sees
// it, regardless of how correct the rest of the handler is.
//
// Those fetches carry the player's session cookie (credentials: "include"),
// so AllowCredentials is true below -- which is exactly what makes the
// allowed-origin computation security-sensitive, not cosmetic:
//
//   - A wildcard ("*") is rejected by browsers when combined with
//     credentialed requests, so it wouldn't even work, but it's also the
//     wrong shape of policy for this case regardless.
//   - Reflecting the request's Origin header back unconditionally (a common
//     hand-rolled shortcut: `w.Header().Set("Access-Control-Allow-Origin",
//     r.Header.Get("Origin"))`) would "work" for the legitimate SPA, but it
//     would just as happily authorize a *different* origin, because the
//     browser lets the calling page's own JS set/observe its Origin header
//     the normal way just by making the request from that page -- there is
//     nothing hard to forge here. Combined with AllowCredentials, that
//     would let any website an admin merely has open in another tab, while
//     their vault session cookie is live, make authenticated admin
//     requests (read the economy config, rewrite the shop, rewrite the
//     item catalog) on that admin's behalf. That's a real CSRF-equivalent
//     hole, not a theoretical one -- credentialed CORS is exactly the
//     mechanism that's supposed to prevent this, and a naive reflection
//     defeats it entirely.
//
// Instead, the allow-list here contains exactly one entry: the vault's own
// known-good origin, computed from cfg.BaseURL (threaded in via
// Dependencies.BaseURL) -- the only place the embedded SPA is ever actually
// served from. go-chi/cors (see isOriginAllowed in its cors.go) only ever
// sets Access-Control-Allow-Origin to a value from this list, and only when
// the incoming Origin header matches one of them; a request from any other
// origin gets no Access-Control-Allow-Origin header in the response at
// all, which is what makes the browser refuse to hand the response back to
// the page's script.
//
// AllowedMethods covers GET and PUT (the only methods every /admin/* route
// uses); OPTIONS doesn't need to be listed explicitly because go-chi/cors
// always treats a preflight's own OPTIONS method as allowed. AllowedHeaders
// covers Content-Type, since every PUT here sends
// "Content-Type: application/json", which is what turns these into
// non-simple requests requiring a preflight in the first place.
func newAdminCORS(baseURL string) func(http.Handler) http.Handler {
	origin := strings.TrimSuffix(baseURL, "/")
	return cors.Handler(cors.Options{
		AllowedOrigins:   []string{origin},
		AllowedMethods:   []string{http.MethodGet, http.MethodPut},
		AllowedHeaders:   []string{"Content-Type"},
		AllowCredentials: true,
	})
}
