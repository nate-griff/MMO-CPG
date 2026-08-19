package auth

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"time"

	"github.com/alexedwards/scs/v2"
	"github.com/google/uuid"
	"golang.org/x/oauth2"

	"modernc.org/sqlite"
	sqlite3 "modernc.org/sqlite/lib"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

const (
	SessionKeyPlayerID = "playerID"
	sessionKeyState    = "oauthState"

	defaultUserInfoURL = "https://discord.com/api/users/@me"
)

var discordEndpoint = oauth2.Endpoint{
	AuthURL:  "https://discord.com/api/oauth2/authorize",
	TokenURL: "https://discord.com/api/oauth2/token",
}

// discordHTTPClient is used for outbound calls to Discord's user-info
// endpoint. A hung Discord call on http.DefaultClient's unbounded timeout
// would otherwise park a goroutine indefinitely on a single-connection-pool
// service, so this gives it an explicit ceiling.
var discordHTTPClient = &http.Client{Timeout: 10 * time.Second}

func NewDiscordOAuthConfig(clientID, clientSecret, baseURL string) *oauth2.Config {
	return &oauth2.Config{
		ClientID:     clientID,
		ClientSecret: clientSecret,
		RedirectURL:  baseURL + "/auth/discord/callback",
		Scopes:       []string{"identify"},
		Endpoint:     discordEndpoint,
	}
}

type Handlers struct {
	OAuthConfig *oauth2.Config
	Sessions    *scs.SessionManager
	Queries     *db.Queries
	DB          *sql.DB
	UserInfoURL string
}

func NewHandlers(cfg *oauth2.Config, sessions *scs.SessionManager, queries *db.Queries, sqlDB *sql.DB) *Handlers {
	return &Handlers{
		OAuthConfig: cfg,
		Sessions:    sessions,
		Queries:     queries,
		DB:          sqlDB,
		UserInfoURL: defaultUserInfoURL,
	}
}

func (h *Handlers) Login(w http.ResponseWriter, r *http.Request) {
	state := uuid.NewString()
	h.Sessions.Put(r.Context(), sessionKeyState, state)
	http.Redirect(w, r, h.OAuthConfig.AuthCodeURL(state), http.StatusFound)
}

type discordUser struct {
	ID       string `json:"id"`
	Username string `json:"username"`
	Avatar   string `json:"avatar"`
}

// discordAvatarURL composes a player's avatar CDN URL from their Discord ID
// and avatar hash. avatarHash is Discord's raw avatar hash, not a URL;
// avatar_url is documented and typed as a URL everywhere it's consumed (DB
// column, models.Player.AvatarURL, the dashboard's TypeScript Player type),
// so this composes the real CDN URL rather than storing the hash as-is.
// Returns "" if the user has no avatar set.
func discordAvatarURL(discordID, avatarHash string) string {
	if avatarHash == "" {
		return ""
	}
	return fmt.Sprintf("https://cdn.discordapp.com/avatars/%s/%s.png", discordID, avatarHash)
}

func (h *Handlers) Callback(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()

	wantState := h.Sessions.GetString(ctx, sessionKeyState)
	gotState := r.URL.Query().Get("state")
	if wantState == "" || gotState != wantState {
		http.Error(w, "invalid oauth state", http.StatusBadRequest)
		return
	}

	code := r.URL.Query().Get("code")
	token, err := h.OAuthConfig.Exchange(ctx, code)
	if err != nil {
		http.Error(w, "oauth exchange failed", http.StatusBadGateway)
		return
	}

	du, err := h.fetchDiscordUser(ctx, token)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}

	player, err := h.Queries.GetPlayerByDiscordID(ctx, du.ID)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		player, err = h.createPlayerWithEconomyDefaults(ctx, du.ID, du.Username, discordAvatarURL(du.ID, du.Avatar))
		if err != nil && isPlayerDiscordIDConflict(err) {
			// Two logins for the same Discord account can now genuinely race
			// (issue #80's fix raised MaxOpenConns above 1), and the loser's
			// INSERT hits players.discord_id's UNIQUE constraint. Unlike
			// sessions.go's Create, there's nothing to reject here: the
			// winner's Player+Wallet+VaultCapacity setup is one atomic
			// transaction (createPlayerWithEconomyDefaults), so it's already
			// complete and safe to adopt outright — re-reading it and
			// continuing this login is strictly better for the player than
			// failing a login that, from their perspective, didn't do
			// anything wrong.
			player, err = h.Queries.GetPlayerByDiscordID(ctx, du.ID)
		}
	case err == nil:
		// Refresh username/avatar on every login so a stale Discord handle
		// (e.g. after the player renamed) never lingers past a login. This
		// also matters for security: RequireAdmin keys off DiscordID, not
		// username, but keeping the displayed username current avoids
		// showing a player's old handle indefinitely.
		player, err = h.Queries.UpdatePlayerProfile(ctx, db.UpdatePlayerProfileParams{
			Username:  du.Username,
			AvatarUrl: sql.NullString{String: discordAvatarURL(du.ID, du.Avatar), Valid: du.Avatar != ""},
			ID:        player.ID,
		})
	}
	if err != nil {
		http.Error(w, "failed to load player", http.StatusInternalServerError)
		return
	}

	if err := h.Sessions.RenewToken(ctx); err != nil {
		http.Error(w, "failed to renew session token", http.StatusInternalServerError)
		return
	}
	h.Sessions.Put(ctx, SessionKeyPlayerID, player.ID)
	h.Sessions.Remove(ctx, sessionKeyState)
	http.Redirect(w, r, "/", http.StatusFound)
}

// isPlayerDiscordIDConflict reports whether err from
// createPlayerWithEconomyDefaults is players.discord_id's UNIQUE constraint
// firing — the shape two concurrent logins for the same Discord account can
// now produce under a real connection pool. Unlike sessions.go Create's
// equivalent check (issue #80's follow-up), this only needs the constraint
// code: createPlayerWithEconomyDefaults's transaction writes as its first
// statement (no read beforehand pins a WAL snapshot that could go stale), so
// there's no busy-family failure mode to account for here — confirmed
// empirically by forcing this exact race and observing SQLITE_CONSTRAINT_UNIQUE
// on the loser in every trial, never SQLITE_BUSY (see
// TestConcurrentCreatePlayerRaceRecoversInsteadOfFailing in discord_test.go).
func isPlayerDiscordIDConflict(err error) bool {
	var sqliteErr *sqlite.Error
	return errors.As(err, &sqliteErr) && sqliteErr.Code() == sqlite3.SQLITE_CONSTRAINT_UNIQUE
}

// createPlayerWithEconomyDefaults creates a new player row along with its
// starting Wallet (balance 0) and VaultCapacity (EconomyConfig's current
// starting_slots), all inside one transaction — a player should never exist
// without a wallet and vault capacity to go with it.
func (h *Handlers) createPlayerWithEconomyDefaults(ctx context.Context, discordID, username, avatarURL string) (db.Player, error) {
	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		return db.Player{}, fmt.Errorf("starting transaction: %w", err)
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	player, err := txQueries.CreatePlayer(ctx, db.CreatePlayerParams{
		ID:        uuid.NewString(),
		DiscordID: discordID,
		Username:  username,
		AvatarUrl: sql.NullString{String: avatarURL, Valid: avatarURL != ""},
	})
	if err != nil {
		return db.Player{}, fmt.Errorf("creating player: %w", err)
	}
	if _, err := txQueries.CreateWallet(ctx, player.ID); err != nil {
		return db.Player{}, fmt.Errorf("creating wallet: %w", err)
	}
	econCfg, err := txQueries.GetEconomyConfig(ctx)
	if err != nil {
		return db.Player{}, fmt.Errorf("loading economy config: %w", err)
	}
	if _, err := txQueries.CreateVaultCapacity(ctx, db.CreateVaultCapacityParams{
		PlayerID: player.ID,
		Slots:    econCfg.StartingSlots,
	}); err != nil {
		return db.Player{}, fmt.Errorf("creating vault capacity: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return db.Player{}, fmt.Errorf("committing new player setup: %w", err)
	}
	return player, nil
}

func (h *Handlers) fetchDiscordUser(ctx context.Context, token *oauth2.Token) (*discordUser, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, h.UserInfoURL, nil)
	if err != nil {
		return nil, errors.New("internal error building discord request")
	}
	req.Header.Set("Authorization", "Bearer "+token.AccessToken)

	resp, err := discordHTTPClient.Do(req)
	if err != nil {
		return nil, errors.New("failed to reach discord")
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return nil, errors.New("discord user fetch failed")
	}

	var du discordUser
	if err := json.NewDecoder(resp.Body).Decode(&du); err != nil {
		return nil, errors.New("invalid discord response")
	}
	return &du, nil
}

func (h *Handlers) Logout(w http.ResponseWriter, r *http.Request) {
	if err := h.Sessions.Destroy(r.Context()); err != nil {
		http.Error(w, "failed to logout", http.StatusInternalServerError)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func RequireSession(sm *scs.SessionManager) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if sm.GetString(r.Context(), SessionKeyPlayerID) == "" {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}
			next.ServeHTTP(w, r)
		})
	}
}

// RequireAdmin gates access to the second, admin-only HTTP listener. It must
// run after RequireSession in the middleware chain (it assumes a valid
// player session already exists) and checks the session's player's Discord
// user ID against allowlist — the same ADMIN_DISCORD_IDS set loaded once at
// startup, not re-read per request. Being on the allowlist is sufficient by
// itself; there is no further activation step.
func RequireAdmin(sessions *scs.SessionManager, queries *db.Queries, allowlist map[string]struct{}) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			playerID := sessions.GetString(r.Context(), SessionKeyPlayerID)
			player, err := queries.GetPlayerByID(r.Context(), playerID)
			if err != nil {
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
			if _, ok := allowlist[player.DiscordID]; !ok {
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
			next.ServeHTTP(w, r)
		})
	}
}
