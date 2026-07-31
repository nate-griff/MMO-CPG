package config

import (
	"fmt"
	"os"
	"strings"
)

type Config struct {
	Port                  string
	DBPath                string
	DiscordClientID       string
	DiscordClientSecret   string
	BaseURL               string
	AdminPort             string
	AdminDiscordUsernames map[string]struct{}
}

func Load() (Config, error) {
	cfg := Config{
		Port:                  getEnvDefault("PORT", "8080"),
		DBPath:                getEnvDefault("DB_PATH", "vault.db"),
		DiscordClientID:       os.Getenv("DISCORD_CLIENT_ID"),
		DiscordClientSecret:   os.Getenv("DISCORD_CLIENT_SECRET"),
		BaseURL:               os.Getenv("BASE_URL"),
		AdminPort:             getEnvDefault("ADMIN_PORT", "8081"),
		AdminDiscordUsernames: parseAllowlist(os.Getenv("ADMIN_DISCORD_USERNAMES")),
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
