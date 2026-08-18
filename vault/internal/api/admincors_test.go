package api

import (
	"database/sql"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/v2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

const testBaseURL = "https://vault.example.com"

// newTestAdminRouterWithBaseURL wires up a real NewAdminRouter with a given
// BaseURL, exactly as cmd/vault/main.go does with cfg.BaseURL. A full
// migrated DB is set up (mirroring newTestAdminRouter in admin_test.go)
// even though the CORS-only tests below never reach a DB-touching handler:
// unauthenticated/preflight requests never get past the CORS or session
// middleware, so this just keeps the fixture consistent with the rest of
// the package rather than relying on that short-circuit.
func newTestAdminRouterWithBaseURL(t *testing.T, baseURL string) http.Handler {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	queries := db.New(sqlDB)
	sessions := scs.New()
	return NewAdminRouter(Dependencies{
		Sessions:       sessions,
		Queries:        queries,
		DB:             sqlDB,
		AdminAllowlist: map[string]struct{}{},
		BaseURL:        baseURL,
	})
}

// TestAdminCORSMatchingOriginGetsHeaders exercises the "actual request"
// (non-preflight) CORS path: a GET carrying the SPA's real Origin header
// should get Access-Control-Allow-Origin echoing exactly that origin, plus
// Access-Control-Allow-Credentials so the browser will let the SPA's script
// read a credentialed response. The request has no session cookie, so the
// downstream RequireSession middleware still 401s it -- CORS header
// presence and auth outcome are orthogonal, which is exactly the point:
// go-chi/cors sets these headers unconditionally on a matching origin
// before the auth chain even runs.
func TestAdminCORSMatchingOriginGetsHeaders(t *testing.T) {
	router := newTestAdminRouterWithBaseURL(t, testBaseURL)

	req := httptest.NewRequest(http.MethodGet, "/admin/economy-config", nil)
	req.Header.Set("Origin", testBaseURL)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != testBaseURL {
		t.Fatalf("expected Access-Control-Allow-Origin %q, got %q", testBaseURL, got)
	}
	if got := rec.Header().Get("Access-Control-Allow-Credentials"); got != "true" {
		t.Fatalf("expected Access-Control-Allow-Credentials: true, got %q", got)
	}
}

// TestAdminCORSNonMatchingOriginGetsNoHeader is the core security assertion
// for this middleware: a request whose Origin is anything other than the
// vault's own configured BaseURL must get NO Access-Control-Allow-Origin
// header at all -- not the request's own origin reflected back, not "*".
// Without this, a page on evil.example.com could read the JSON response to
// a credentialed cross-origin request made on a logged-in admin's behalf.
func TestAdminCORSNonMatchingOriginGetsNoHeader(t *testing.T) {
	router := newTestAdminRouterWithBaseURL(t, testBaseURL)

	req := httptest.NewRequest(http.MethodGet, "/admin/economy-config", nil)
	req.Header.Set("Origin", "https://evil.example.com")
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != "" {
		t.Fatalf("expected no Access-Control-Allow-Origin header for a non-matching origin, got %q", got)
	}
	if got := rec.Header().Get("Access-Control-Allow-Credentials"); got != "" {
		t.Fatalf("expected no Access-Control-Allow-Credentials header for a non-matching origin, got %q", got)
	}
}

// TestAdminCORSPreflightMatchingOrigin walks through the exact preflight a
// browser sends before a PUT /admin/economy-config (Content-Type:
// application/json makes it a non-simple request): OPTIONS, with Origin,
// Access-Control-Request-Method, and Access-Control-Request-Headers set.
// The response must be a clean 2xx with no body and the headers the
// browser needs to decide whether to actually send the PUT.
func TestAdminCORSPreflightMatchingOrigin(t *testing.T) {
	router := newTestAdminRouterWithBaseURL(t, testBaseURL)

	req := httptest.NewRequest(http.MethodOptions, "/admin/economy-config", nil)
	req.Header.Set("Origin", testBaseURL)
	req.Header.Set("Access-Control-Request-Method", "PUT")
	req.Header.Set("Access-Control-Request-Headers", "Content-Type")
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code < 200 || rec.Code >= 300 {
		t.Fatalf("expected a 2xx response to the preflight, got %d: %s", rec.Code, rec.Body.String())
	}
	if rec.Body.Len() != 0 {
		t.Fatalf("expected an empty preflight response body, got %q", rec.Body.String())
	}
	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != testBaseURL {
		t.Fatalf("expected Access-Control-Allow-Origin %q on preflight, got %q", testBaseURL, got)
	}
	if got := rec.Header().Get("Access-Control-Allow-Credentials"); got != "true" {
		t.Fatalf("expected Access-Control-Allow-Credentials: true on preflight, got %q", got)
	}
	if got := rec.Header().Get("Access-Control-Allow-Methods"); got != "PUT" {
		t.Fatalf("expected Access-Control-Allow-Methods to authorize PUT, got %q", got)
	}
	if got := rec.Header().Get("Access-Control-Allow-Headers"); got != "Content-Type" {
		t.Fatalf("expected Access-Control-Allow-Headers to authorize Content-Type, got %q", got)
	}
}

// TestAdminCORSPreflightNonMatchingOrigin confirms the same non-matching-
// origin rejection applies during the preflight, not just the actual
// request: without a matching Access-Control-Allow-Origin on the preflight
// response, the browser never sends the real PUT at all.
func TestAdminCORSPreflightNonMatchingOrigin(t *testing.T) {
	router := newTestAdminRouterWithBaseURL(t, testBaseURL)

	req := httptest.NewRequest(http.MethodOptions, "/admin/economy-config", nil)
	req.Header.Set("Origin", "https://evil.example.com")
	req.Header.Set("Access-Control-Request-Method", "PUT")
	req.Header.Set("Access-Control-Request-Headers", "Content-Type")
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != "" {
		t.Fatalf("expected no Access-Control-Allow-Origin header on a non-matching preflight, got %q", got)
	}
}

// TestAdminCORSPreflightBypassesAuth confirms the middleware ordering
// documented in NewAdminRouter: a preflight from the legitimate origin
// succeeds even with zero session cookie and an empty admin allowlist,
// because the fetch spec never attaches credentials to a preflight
// request -- if CORS ran after RequireSession/RequireAdmin instead, every
// real preflight in production would 401/403 before the browser ever saw
// the CORS headers it needs, and the actual PUT would never be sent.
func TestAdminCORSPreflightBypassesAuth(t *testing.T) {
	router := newTestAdminRouterWithBaseURL(t, testBaseURL)

	req := httptest.NewRequest(http.MethodOptions, "/admin/economy-config", nil)
	req.Header.Set("Origin", testBaseURL)
	req.Header.Set("Access-Control-Request-Method", "PUT")
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code < 200 || rec.Code >= 300 {
		t.Fatalf("expected preflight to succeed without a session, got %d: %s", rec.Code, rec.Body.String())
	}
}
