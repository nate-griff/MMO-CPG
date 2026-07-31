package config

import "testing"

func TestLoadFailsFastOnMissingRequiredVars(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "")
	t.Setenv("DISCORD_CLIENT_SECRET", "")
	t.Setenv("BASE_URL", "")

	_, err := Load()
	if err == nil {
		t.Fatal("expected an error when required vars are missing")
	}
}

func TestLoadSucceedsWithRequiredVarsAndDefaults(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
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
}

func TestLoadDefaultsAdminPortAndEmptyAllowlist(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
	t.Setenv("ADMIN_PORT", "")
	t.Setenv("ADMIN_DISCORD_USERNAMES", "")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.AdminPort != "8081" {
		t.Errorf("expected default admin port 8081, got %q", cfg.AdminPort)
	}
	if len(cfg.AdminDiscordUsernames) != 0 {
		t.Errorf("expected empty allowlist, got %v", cfg.AdminDiscordUsernames)
	}
}

func TestLoadParsesAdminAllowlist(t *testing.T) {
	t.Setenv("DISCORD_CLIENT_ID", "id")
	t.Setenv("DISCORD_CLIENT_SECRET", "secret")
	t.Setenv("BASE_URL", "http://localhost:8080")
	t.Setenv("ADMIN_DISCORD_USERNAMES", " alice, bob ,,charlie")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	want := []string{"alice", "bob", "charlie"}
	if len(cfg.AdminDiscordUsernames) != len(want) {
		t.Fatalf("expected %d admins, got %d: %v", len(want), len(cfg.AdminDiscordUsernames), cfg.AdminDiscordUsernames)
	}
	for _, name := range want {
		if _, ok := cfg.AdminDiscordUsernames[name]; !ok {
			t.Errorf("expected %q in allowlist", name)
		}
	}
}
