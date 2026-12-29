package auth

import (
	"net/http"
	"strings"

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

// Values of the vouched_by columns, besides "server:<id>".
const (
	// VouchedByClient marks what a player's own game reported.
	VouchedByClient = "client"
	// VouchedByVault marks what the vault made itself, such as a purchase.
	VouchedByVault = "vault"

	vouchedByServerPrefix = "server:"
)

// VouchedBy is the vouched_by value for what this caller brings into the
// vault. Anything but a game server counts as a client.
func (c Caller) VouchedBy() string {
	if c.Kind == CallerServer {
		return vouchedByServerPrefix + c.ServerID
	}
	return VouchedByClient
}

// LeastTrusted returns whichever of two vouched_by values is trusted less, or
// the first if they rank the same. A client ranks below a game server, which
// ranks below the vault.
func LeastTrusted(a, b string) string {
	if vouchedByRank(b) < vouchedByRank(a) {
		return b
	}
	return a
}

func vouchedByRank(v string) int {
	switch {
	case v == VouchedByVault:
		return 2
	case strings.HasPrefix(v, vouchedByServerPrefix):
		return 1
	default:
		return 0
	}
}

// contextKey is unexported so that no other package's context values can
// collide with the ones set here.
type contextKey int

// callerContextKey holds the Caller that RequireAdapterTokenOrSession resolved
// from an Authorization header. serverIDContextKey holds the server that
// RequireServer let through.
const (
	callerContextKey contextKey = iota
	serverIDContextKey
)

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
