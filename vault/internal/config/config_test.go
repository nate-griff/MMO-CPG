package config

import "testing"

func TestLoadFailsFastOnMissingRequiredVars(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "")
	t.Setenv("DISCORD_CLIENT_SECRET", "")
	t.Setenv("BASE_URL", "")
	t.Setenv("ADMIN_BASE_URL", "")

	_, err := Load()
	if err == nil {
		t.Fatal("expected an error when required vars are missing")
	}
}

// TestLoadFailsFastOnMissingAdminBaseURL guards ADMIN_BASE_URL specifically:
// every other required var present, only ADMIN_BASE_URL missing, still
// fails fast rather than falling back to some default that would silently
// build a wrong Discord OAuth redirect URI for the admin surface.
func TestLoadFailsFastOnMissingAdminBaseURL(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
	t.Setenv("ADMIN_BASE_URL", "")

	_, err := Load()
	if err == nil {
		t.Fatal("expected an error when ADMIN_BASE_URL is missing")
	}
}

func TestLoadSucceedsWithRequiredVarsAndDefaults(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
	t.Setenv("ADMIN_BASE_URL", "http://localhost:8081")
	t.Setenv("PORT", "")
	t.Setenv("DB_PATH", "")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Port != "8080" {
		t.Errorf("expected default port 8080, got %q", cfg.Port)
	}
	if cfg.DBPath != "vault.db" {
		t.Errorf("expected default db path vault.db, got %q", cfg.DBPath)
	}
	if cfg.AdminBaseURL != "http://localhost:8081" {
		t.Errorf("expected admin base url http://localhost:8081, got %q", cfg.AdminBaseURL)
	}
}

func TestLoadDefaultsAdminPortAndEmptyAllowlist(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
	t.Setenv("ADMIN_BASE_URL", "http://localhost:8081")
	t.Setenv("ADMIN_PORT", "")
	t.Setenv("ADMIN_DISCORD_IDS", "")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.AdminPort != "8081" {
		t.Errorf("expected default admin port 8081, got %q", cfg.AdminPort)
	}
	if len(cfg.AdminDiscordIDs) != 0 {
		t.Errorf("expected empty allowlist, got %v", cfg.AdminDiscordIDs)
	}
}

func TestLoadParsesAdminAllowlist(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
	t.Setenv("ADMIN_BASE_URL", "http://localhost:8081")
	t.Setenv("ADMIN_DISCORD_IDS", " 111111111111111111, 222222222222222222 ,,333333333333333333")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	want := []string{"111111111111111111", "222222222222222222", "333333333333333333"}
	if len(cfg.AdminDiscordIDs) != len(want) {
		t.Fatalf("expected %d admins, got %d: %v", len(want), len(cfg.AdminDiscordIDs), cfg.AdminDiscordIDs)
	}
	for _, id := range want {
		if _, ok := cfg.AdminDiscordIDs[id]; !ok {
			t.Errorf("expected %q in allowlist", id)
		}
	}
}

func TestLoadClientIPHeader(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
	t.Setenv("ADMIN_BASE_URL", "http://localhost:8081")

	for _, tc := range []struct{ raw, want string }{
		{"", ""},
		{"  CF-Connecting-IP  ", "CF-Connecting-IP"},
	} {
		t.Setenv("CLIENT_IP_HEADER", tc.raw)
		cfg, err := Load()
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		if cfg.ClientIPHeader != tc.want {
			t.Errorf("CLIENT_IP_HEADER=%q: expected %q, got %q", tc.raw, tc.want, cfg.ClientIPHeader)
		}
	}
}
