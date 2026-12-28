package api

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

// TestStartRateLimiterRejectsRapidCallsFromSameClient exercises item 3a end
// to end through the real router. httptest.NewRequest defaults RemoteAddr to
// the same value ("192.0.2.1:1234") on every call unless overridden, which
// is exactly what's needed here to simulate "the same client, calling
// repeatedly" -- see net/http/httptest's own doc comment on NewRequest.
//
// startLinkRateBurst (router.go) allows 5 requests through before the
// limiter engages, so the 6th rapid call in this test is the first one
// expected to be rejected.
func TestStartRateLimiterRejectsRapidCallsFromSameClient(t *testing.T) {
	router, _, _, _ := newTestRouter(t)

	for i := 0; i < startLinkRateBurst; i++ {
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
		if rec.Code != http.StatusOK {
			t.Fatalf("call %d: expected 200 within the burst allowance, got %d: %s", i+1, rec.Code, rec.Body.String())
		}
	}

	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	if rec.Code != http.StatusTooManyRequests {
		t.Fatalf("expected 429 once the burst allowance is exhausted, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestStartRateLimiterTracksClientsIndependently proves the limiter is
// keyed per-IP, not a single shared bucket for the whole process: a
// different client (a different RemoteAddr) exhausting the first client's
// burst must not affect a second client's own independent allowance.
func TestStartRateLimiterTracksClientsIndependently(t *testing.T) {
	router, _, _, _ := newTestRouter(t)

	for i := 0; i < startLinkRateBurst; i++ {
		req := httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil)
		req.RemoteAddr = "203.0.113.1:5555"
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("client A call %d: expected 200, got %d: %s", i+1, rec.Code, rec.Body.String())
		}
	}
	exhaustedReq := httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil)
	exhaustedReq.RemoteAddr = "203.0.113.1:5555"
	exhaustedRec := httptest.NewRecorder()
	router.ServeHTTP(exhaustedRec, exhaustedReq)
	if exhaustedRec.Code != http.StatusTooManyRequests {
		t.Fatalf("expected client A's burst to be exhausted (429), got %d", exhaustedRec.Code)
	}

	otherReq := httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil)
	otherReq.RemoteAddr = "198.51.100.7:6666"
	otherRec := httptest.NewRecorder()
	router.ServeHTTP(otherRec, otherReq)
	if otherRec.Code != http.StatusOK {
		t.Fatalf("expected a different client IP to have its own untouched allowance, got %d: %s", otherRec.Code, otherRec.Body.String())
	}
}

// TestStartRateLimiterAllowsNormalInfrequentUsage covers the other half of
// item 3a's brief: a real player's actual usage pattern (call once, maybe
// retry once or twice, nowhere near the burst ceiling) must be completely
// unaffected by the limiter.
func TestStartRateLimiterAllowsNormalInfrequentUsage(t *testing.T) {
	router, _, _, _ := newTestRouter(t)

	for i := 0; i < 3; i++ {
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
		if rec.Code != http.StatusOK {
			t.Fatalf("call %d: a normal, well-under-burst call pattern should never be rate limited, got %d: %s", i+1, rec.Code, rec.Body.String())
		}
	}
}

func TestClientIPParsesHostFromRemoteAddr(t *testing.T) {
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	req.RemoteAddr = "203.0.113.5:54321"
	if got := clientIP(req); got != "203.0.113.5" {
		t.Fatalf("expected host-only IP %q, got %q", "203.0.113.5", got)
	}
}

func TestClientIPFallsBackToRawRemoteAddrWhenUnparseable(t *testing.T) {
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	req.RemoteAddr = "not-a-host-port"
	if got := clientIP(req); got != "not-a-host-port" {
		t.Fatalf("expected raw fallback %q, got %q", "not-a-host-port", got)
	}
}
