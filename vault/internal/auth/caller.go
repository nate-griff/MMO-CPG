package auth

import (
	"net/http"

	"github.com/alexedwards/scs/v2"
)

// CallerKind says which kind of credential a request came in with. The zero
// value is a request with none, and is never trusted as a dashboard.
type CallerKind int

const (
	// CallerDashboard is a player signed in on the web dashboard.
	CallerDashboard CallerKind = iota + 1
	// CallerClient is one player's game client, using an adapter token.
	CallerClient
	// CallerServer is a registered game server acting for a player.
	CallerServer
)

// Caller is who a request acts for and what it came in as.
type Caller struct {
	PlayerID string
	Kind     CallerKind
	// GameID is the one game a client or server is linked to. It is empty for
	// the dashboard, which is not tied to a game.
	GameID string
	// ServerID is set only for CallerServer.
	ServerID string
}

// contextKey is unexported so that no other package's context values can
// collide with the ones set here.
type contextKey int

// callerContextKey holds the Caller that RequireAdapterTokenOrSession resolved
// from an Authorization header.
const callerContextKey contextKey = iota

// CallerFrom returns the caller of a request that RequireAdapterTokenOrSession
// or RequireSession let through. The request context comes first: only an
// Authorization header fills it, and such a request never touches the cookie
// session store. A dashboard request carries nothing there and is read from its
// cookie session.
func CallerFrom(r *http.Request, sessions *scs.SessionManager) Caller {
	if c, ok := r.Context().Value(callerContextKey).(Caller); ok && c.PlayerID != "" {
		return c
	}
	if id := sessions.GetString(r.Context(), SessionKeyPlayerID); id != "" {
		return Caller{PlayerID: id, Kind: CallerDashboard}
	}
	return Caller{}
}

// PlayerID returns the authenticated player id for the current request,
// whichever kind of caller it came from. Handlers should call this, or
// CallerFrom, instead of reading SessionKeyPlayerID out of the session
// directly, so they resolve the player correctly under every auth path.
func PlayerID(r *http.Request, sessions *scs.SessionManager) string {
	return CallerFrom(r, sessions).PlayerID
}
