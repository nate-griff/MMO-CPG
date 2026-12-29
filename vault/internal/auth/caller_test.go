package auth

import "testing"

func TestVouchedBy(t *testing.T) {
	for _, tc := range []struct {
		caller Caller
		want   string
	}{
		{Caller{Kind: CallerClient, GameID: "minecraft"}, "client"},
		{Caller{Kind: CallerDashboard}, "client"},
		{Caller{Kind: CallerServer, ServerID: "s1"}, "server:s1"},
	} {
		if got := tc.caller.VouchedBy(); got != tc.want {
			t.Errorf("%+v: got %q, want %q", tc.caller, got, tc.want)
		}
	}
}
