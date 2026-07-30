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
}

func Load() (Config, error) {
	cfg := Config{
		Port:                getEnvDefault("PORT", "8080"),
		DBPath:              getEnvDefault("DB_PATH", "vault.db"),
		DiscordClientID:     os.Getenv("DISCORD_CLIENT_ID"),
		DiscordClientSecret: os.Getenv("DISCORD_CLIENT_SECRET"),
		BaseURL:             os.Getenv("BASE_URL"),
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
