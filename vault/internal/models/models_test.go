package models

import (
	"database/sql"
	"encoding/json"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestCanonicalItemsFromDBEmptyEncodesAsEmptyArray(t *testing.T) {
	items, err := CanonicalItemsFromDB(nil)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if items == nil {
		t.Fatal("expected non-nil empty slice")
	}
	b, err := json.Marshal(items)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if string(b) != "[]" {
		t.Fatalf("expected JSON '[]', got %q", string(b))
	}
}

func TestCanonicalItemFromDBParsesStatsAndTags(t *testing.T) {
	row := db.CanonicalItem{
		ID:          "item-1",
		OwnerID:     "player-1",
		Category:    "Weapon",
		Subcategory: "Sword",
		Tier:        3,
		Material:    sql.NullString{String: "Diamond", Valid: true},
		StatsJson:   `{"power":0.8,"durability":0.5}`,
		Quantity:    1,
		OriginGame:  "minecraft",
		TagsJson:    `["starter","enchanted"]`,
		VaultState:  "Stored",
	}

	item, err := CanonicalItemFromDB(row)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if item.Material != "Diamond" {
		t.Errorf("expected Material 'Diamond', got %q", item.Material)
	}
	if item.Stats.Power == nil || *item.Stats.Power != 0.8 {
		t.Errorf("expected Stats.Power 0.8, got %v", item.Stats.Power)
	}
	if len(item.Tags) != 2 || item.Tags[0] != "starter" {
		t.Errorf("expected tags [starter enchanted], got %v", item.Tags)
	}
}
