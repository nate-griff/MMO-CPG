package catalog

import (
	"database/sql"
	"path/filepath"
	"testing"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newTestQueries(t *testing.T) *db.Queries {
	t.Helper()
	sqlDB, err := sql.Open("sqlite", filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB)
}

func TestForwardLookupFindsSeededDiamondSword(t *testing.T) {
	q := newTestQueries(t)
	mapping, err := ForwardLookup(t.Context(), q, "minecraft", "minecraft:diamond_sword")
	if err != nil {
		t.Fatalf("ForwardLookup: %v", err)
	}
	if mapping.Category != "Weapon" || mapping.Subcategory != "Sword" || mapping.BaseTier != 7 {
		t.Errorf("got %+v, want Category=Weapon Subcategory=Sword BaseTier=7", mapping)
	}
}

func TestForwardLookupReturnsErrNotFoundForUnknownItem(t *testing.T) {
	q := newTestQueries(t)
	if _, err := ForwardLookup(t.Context(), q, "minecraft", "minecraft:not_a_real_item"); err != ErrNotFound {
		t.Errorf("expected ErrNotFound, got %v", err)
	}
}

func TestReverseLookupFindsSeededDiamondSword(t *testing.T) {
	q := newTestQueries(t)
	mapping, err := ReverseLookup(t.Context(), q, "minecraft", "Weapon", "Sword", "Diamond")
	if err != nil {
		t.Fatalf("ReverseLookup: %v", err)
	}
	if mapping.NativeItemID != "minecraft:diamond_sword" {
		t.Errorf("got NativeItemID=%q, want minecraft:diamond_sword", mapping.NativeItemID)
	}
}

func TestReverseLookupFindsSeededMaterialWithNoMaterialField(t *testing.T) {
	// Cobblestone: category=BuildingBlock, subcategory=Cobblestone, material=NULL.
	q := newTestQueries(t)
	mapping, err := ReverseLookup(t.Context(), q, "minecraft", "BuildingBlock", "Cobblestone", "")
	if err != nil {
		t.Fatalf("ReverseLookup: %v", err)
	}
	if mapping.NativeItemID != "minecraft:cobblestone" {
		t.Errorf("got NativeItemID=%q, want minecraft:cobblestone", mapping.NativeItemID)
	}
}
