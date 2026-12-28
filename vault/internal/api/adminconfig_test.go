package api

import (
	"encoding/json"
	"net/http"
	"testing"
)

const economyConfigPath = "/admin/economy-config"

func economyConfigBody(bandBaseCost int) map[string]any {
	return map[string]any{
		"startingSlots": 10, "slotsPerBand": 2, "bandBaseCost": bandBaseCost,
		"bandGrowthPercent": 10, "maxSlots": 500,
	}
}

func storedBandBaseCost(t *testing.T, body []byte) int64 {
	t.Helper()
	var cfg economyConfigResponse
	if err := json.Unmarshal(body, &cfg); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	return cfg.BandBaseCost
}

func TestAdminEconomyConfigRejectsStaleIfMatch(t *testing.T) {
	send := newAdminRequester(t)
	loaded := send(http.MethodGet, economyConfigPath, "", nil).Header().Get("ETag")
	if loaded == "" {
		t.Fatal("expected the config to carry an ETag")
	}

	first := send(http.MethodPut, economyConfigPath, loaded, economyConfigBody(30))
	if first.Code != http.StatusOK {
		t.Fatalf("expected the first save to succeed, got %d: %s", first.Code, first.Body.String())
	}
	second := send(http.MethodPut, economyConfigPath, loaded, economyConfigBody(40))
	if second.Code != http.StatusConflict {
		t.Fatalf("expected 409 for a save from an old copy, got %d: %s", second.Code, second.Body.String())
	}

	got := storedBandBaseCost(t, send(http.MethodGet, economyConfigPath, "", nil).Body.Bytes())
	if got != 30 {
		t.Fatalf("expected the first save to survive, got bandBaseCost %d", got)
	}
}

// One admin saving twice without reloading: the PUT's own ETag has to match
// what a fresh GET would return.
func TestAdminEconomyConfigReturnsETagForNextSave(t *testing.T) {
	send := newAdminRequester(t)
	loaded := send(http.MethodGet, economyConfigPath, "", nil).Header().Get("ETag")

	first := send(http.MethodPut, economyConfigPath, loaded, economyConfigBody(30))
	if first.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", first.Code, first.Body.String())
	}
	saved := first.Header().Get("ETag")
	if saved == "" || saved == loaded {
		t.Fatalf("expected a new ETag after a change, got %q (was %q)", saved, loaded)
	}
	if listed := send(http.MethodGet, economyConfigPath, "", nil).Header().Get("ETag"); listed != saved {
		t.Fatalf("expected the PUT's ETag %q to match the GET's %q", saved, listed)
	}
	if second := send(http.MethodPut, economyConfigPath, saved, economyConfigBody(40)); second.Code != http.StatusOK {
		t.Fatalf("expected the next save to succeed, got %d: %s", second.Code, second.Body.String())
	}
}

// Scripts and older dashboards send no If-Match and keep working.
func TestAdminEconomyConfigWithoutIfMatchOverwrites(t *testing.T) {
	send := newAdminRequester(t)
	rec := send(http.MethodPut, economyConfigPath, "", economyConfigBody(30))
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := storedBandBaseCost(t, rec.Body.Bytes()); got != 30 {
		t.Fatalf("expected the saved config in the response, got bandBaseCost %d", got)
	}
}
