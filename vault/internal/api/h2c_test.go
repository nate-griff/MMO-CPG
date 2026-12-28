package api

import (
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"

	"golang.org/x/net/http2"
)

// newH2CTestServer starts a real listener serving the player-facing router
// with the stdlib's native h2c support enabled (http.Server.Protocols with
// SetUnencryptedHTTP2(true)), exactly the way cmd/vault/main.go configures
// it before calling ListenAndServe. httptest.NewUnstartedServer + Start()
// (unlike httptest.NewRecorder(), used by the rest of this package's tests)
// binds an actual net.Listener and runs a real *http.Server over TCP, which
// is required to prove anything about protocol negotiation: ServeHTTP-style
// tests never open a connection at all, so they can't distinguish HTTP/1.1
// from HTTP/2.
func newH2CTestServer(t *testing.T) *httptest.Server {
	t.Helper()
	router, _, _, _ := newTestRouter(t)
	server := httptest.NewUnstartedServer(router)
	protocols := new(http.Protocols)
	protocols.SetHTTP1(true)
	protocols.SetUnencryptedHTTP2(true)
	server.Config.Protocols = protocols
	server.Start()
	t.Cleanup(server.Close)
	return server
}

// TestH2CNegotiatesHTTP2 proves that the h2c configuration applied in
// cmd/vault/main.go actually lets a client negotiate real HTTP/2 framing
// over a plain (non-TLS) TCP connection. The stdlib's http.Client/Transport
// has no way to initiate h2c itself, so the test client here uses
// golang.org/x/net/http2's Transport (a client-only use -- the deprecated
// piece was h2c.NewHandler on the server side, not this package) with
// AllowHTTP set and DialTLS overridden to dial a plain (non-TLS) connection,
// which is what makes the client attempt HTTP/2 over cleartext instead of
// assuming HTTP/1.1. The assertion is on the response's negotiated protocol
// (ProtoMajor), not merely that the request succeeded -- a plain HTTP/1.1
// fallback would also succeed, which would make the test a false positive.
func TestH2CNegotiatesHTTP2(t *testing.T) {
	server := newH2CTestServer(t)

	client := &http.Client{
		Transport: &http2.Transport{
			AllowHTTP: true,
			DialTLS: func(network, addr string, _ *tls.Config) (net.Conn, error) {
				return net.Dial(network, addr)
			},
		},
	}

	resp, err := client.Get(server.URL + "/healthz")
	if err != nil {
		t.Fatalf("h2c request failed: %v", err)
	}
	defer resp.Body.Close()

	if resp.ProtoMajor != 2 {
		t.Fatalf("expected the response to be negotiated over HTTP/2 (ProtoMajor=2), got ProtoMajor=%d (Proto=%q) -- h2c negotiation did not actually happen", resp.ProtoMajor, resp.Proto)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatalf("reading body: %v", err)
	}
	if string(body) != "ok" {
		t.Fatalf("expected body %q, got %q", "ok", string(body))
	}
}

// TestH2CBackwardCompatibleWithHTTP1 proves the h2c wrap is strictly
// additive: a genuinely plain HTTP/1.1 client (the shape of every other
// test in this package, curl, and any reverse proxy not specifically
// configured for h2c) still gets a normal, correct response from the same
// h2c-wrapped server, unchanged. http.Get / the default http.Transport
// never attempts HTTP/2 over a non-TLS connection (net/http only
// auto-negotiates HTTP/2 via TLS ALPN), so this is a genuinely plain
// HTTP/1.1 request against the wrapped handler, not just an assertion in a
// comment.
func TestH2CBackwardCompatibleWithHTTP1(t *testing.T) {
	server := newH2CTestServer(t)

	resp, err := http.Get(server.URL + "/healthz")
	if err != nil {
		t.Fatalf("http/1.1 request failed: %v", err)
	}
	defer resp.Body.Close()

	if resp.ProtoMajor != 1 {
		t.Fatalf("expected a plain HTTP/1.x response (ProtoMajor=1), got ProtoMajor=%d (Proto=%q)", resp.ProtoMajor, resp.Proto)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatalf("reading body: %v", err)
	}
	if string(body) != "ok" {
		t.Fatalf("expected body %q, got %q", "ok", string(body))
	}
}
