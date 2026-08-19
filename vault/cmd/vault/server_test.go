package main

import (
	"net/http"
	"testing"
)

// TestNewHTTPServerSetsConfiguredTimeouts pins the exact values chosen for
// issue #72 item 4: a plain assertion against the constructed *http.Server,
// per the brief -- graceful shutdown itself is exercised by a reasoned
// trace-through in the report rather than an integration test (see the
// report's "an in-flight request during SIGTERM" section for why a real
// slow-client simulation wasn't judged worth the harness complexity here).
func TestNewHTTPServerSetsConfiguredTimeouts(t *testing.T) {
	protocols := new(http.Protocols)
	protocols.SetHTTP1(true)
	protocols.SetUnencryptedHTTP2(true)

	srv := newHTTPServer(":9999", http.NotFoundHandler(), protocols)

	if srv.ReadTimeout != httpReadTimeout {
		t.Errorf("ReadTimeout: expected %s, got %s", httpReadTimeout, srv.ReadTimeout)
	}
	if srv.WriteTimeout != httpWriteTimeout {
		t.Errorf("WriteTimeout: expected %s, got %s", httpWriteTimeout, srv.WriteTimeout)
	}
	if srv.IdleTimeout != httpIdleTimeout {
		t.Errorf("IdleTimeout: expected %s, got %s", httpIdleTimeout, srv.IdleTimeout)
	}
	if srv.Addr != ":9999" {
		t.Errorf("Addr: expected %q, got %q", ":9999", srv.Addr)
	}
	if srv.Protocols != protocols {
		t.Error("expected the passed-in Protocols value to be carried through unchanged (item 4's brief: don't touch the h2c/Protocols setup)")
	}
}

// TestNewHTTPServerBuildsIndependentServersForPlayerAndAdmin guards against
// the two listeners silently sharing more state than they should (e.g. one
// *http.Server value reused for both Addr values by mistake) -- main()
// calls newHTTPServer once per listener specifically so playerServer and
// adminServer can never drift apart on these fields, and this test pins
// that they are in fact two distinct values with their own Addr.
func TestNewHTTPServerBuildsIndependentServersForPlayerAndAdmin(t *testing.T) {
	protocols := new(http.Protocols)
	protocols.SetHTTP1(true)
	protocols.SetUnencryptedHTTP2(true)

	player := newHTTPServer(":8080", http.NotFoundHandler(), protocols)
	admin := newHTTPServer(":8081", http.NotFoundHandler(), protocols)

	if player == admin {
		t.Fatal("expected two distinct *http.Server values, got the same pointer")
	}
	if player.Addr == admin.Addr {
		t.Fatalf("expected different Addr values, both got %q", player.Addr)
	}
	if player.ReadTimeout != admin.ReadTimeout || player.WriteTimeout != admin.WriteTimeout || player.IdleTimeout != admin.IdleTimeout {
		t.Error("expected both servers to share the same timeout policy")
	}
}
