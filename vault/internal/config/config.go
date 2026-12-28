package config

import (
	"fmt"
	"os"
	"strings"
)

type Config struct {
	Port                string
	DBPath              string
	DiscordClientID     string
	DiscordClientSecret string
	BaseURL             string
	AdminPort           string
	// AdminBaseURL is the admin surface's own public origin (e.g.
	// "https://admin.example.com") -- a sibling hostname to BaseURL, not a
	// path or port on it. It's used the same way BaseURL is used for the
	// player-facing OAuth redirect: to build the admin router's own
	// Discord OAuth redirect URI (see auth.NewDiscordOAuthConfig and
	// cmd/vault/main.go). Required, no default, since guessing wrong here
	// silently breaks admin login (a mismatched redirect URI fails the
	// OAuth exchange) rather than failing loudly.
	AdminBaseURL    string
	AdminDiscordIDs map[string]struct{}
	// ClientIPHeader names the request header a reverse proxy or tunnel puts
	// the client's address in (CLIENT_IP_HEADER). Empty, the default, means
	// no header is trusted.
	ClientIPHeader string
}

func Load() (Config, error) {
	cfg := Config{
		Port:                getEnvDefault("PORT", "8080"),
		DBPath:              getEnvDefault("DB_PATH", "vault.db"),
		DiscordClientID:     os.Getenv("DISCORD_CLIENT_ID"),
		DiscordClientSecret: os.Getenv("DISCORD_CLIENT_SECRET"),
		BaseURL:             os.Getenv("BASE_URL"),
		AdminPort:           getEnvDefault("ADMIN_PORT", "8081"),
		AdminBaseURL:        os.Getenv("ADMIN_BASE_URL"),
		AdminDiscordIDs:     parseAllowlist(os.Getenv("ADMIN_DISCORD_IDS")),
		ClientIPHeader:      strings.TrimSpace(os.Getenv("CLIENT_IP_HEADER")),
	}

	var missing []string
	if cfg.DiscordClientID == "" {
		missing = append(missing, "DISCORD_CLIENT_ID")
	}
	if cfg.DiscordClientSecret == "" {
		missing = append(missing, "DISCORD_CLIENT_SECRET")
	}
	if cfg.BaseURL == "" {
		missing = append(missing, "BASE_URL")
	}
	if cfg.AdminBaseURL == "" {
		missing = append(missing, "ADMIN_BASE_URL")
	}
	if len(missing) > 0 {
		return Config{}, fmt.Errorf("missing required environment variables: %s", strings.Join(missing, ", "))
	}

	return cfg, nil
}

func getEnvDefault(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

func parseAllowlist(raw string) map[string]struct{} {
	allowlist := map[string]struct{}{}
	for _, name := range strings.Split(raw, ",") {
		name = strings.TrimSpace(name)
		if name == "" {
			continue
		}
		allowlist[name] = struct{}{}
	}
	return allowlist
}
