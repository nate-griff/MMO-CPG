package models

import (
	"encoding/json"
	"fmt"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type Player struct {
	ID        string `json:"id"`
	Username  string `json:"username"`
	AvatarURL string `json:"avatarUrl,omitempty"`
}

func PlayerFromDB(p db.Player) Player {
	return Player{
		ID:        p.ID,
		Username:  p.Username,
		AvatarURL: p.AvatarUrl.String,
	}
}

type Stats struct {
	Power      *float64 `json:"power,omitempty"`
	Durability *float64 `json:"durability,omitempty"`
	Defense    *float64 `json:"defense,omitempty"`
}

type CanonicalItem struct {
	ID           string   `json:"id"`
	OwnerID      string   `json:"ownerId"`
	Category     string   `json:"category"`
	Subcategory  string   `json:"subcategory"`
	Tier         int64    `json:"tier"`
	Material     string   `json:"material,omitempty"`
	Element      string   `json:"element,omitempty"`
	Stats        Stats    `json:"stats"`
	Quantity     int64    `json:"quantity"`
	OriginGame   string   `json:"originGame"`
	OriginItemID string   `json:"originItemId"`
	Tags         []string `json:"tags"`
	VaultState   string   `json:"vaultState"`
	// VouchedBy is who last brought the item into the vault: "client",
	// "server:<id>" or "vault".
	VouchedBy string `json:"vouchedBy"`
}

func CanonicalItemFromDB(row db.CanonicalItem) (CanonicalItem, error) {
	var stats Stats
	if err := json.Unmarshal([]byte(row.StatsJson), &stats); err != nil {
		return CanonicalItem{}, fmt.Errorf("parsing stats_json for item %s: %w", row.ID, err)
	}
	tags := []string{}
	if err := json.Unmarshal([]byte(row.TagsJson), &tags); err != nil {
		return CanonicalItem{}, fmt.Errorf("parsing tags_json for item %s: %w", row.ID, err)
	}
	return CanonicalItem{
		ID:           row.ID,
		OwnerID:      row.OwnerID,
		Category:     row.Category,
		Subcategory:  row.Subcategory,
		Tier:         row.Tier,
		Material:     row.Material.String,
		Element:      row.Element.String,
		Stats:        stats,
		Quantity:     row.Quantity,
		OriginGame:   row.OriginGame,
		OriginItemID: row.OriginItemID,
		Tags:         tags,
		VaultState:   row.VaultState,
		VouchedBy:    row.VouchedBy,
	}, nil
}

// CanonicalItemsFromDB always returns a non-nil slice, even for zero rows,
// so the API encodes an empty list as JSON `[]` rather than `null`.
// sqlc's generated ListItemsByOwner returns a nil []db.CanonicalItem for
// zero rows (verified), so this must not rely on len(rows) alone.
func CanonicalItemsFromDB(rows []db.CanonicalItem) ([]CanonicalItem, error) {
	items := make([]CanonicalItem, 0, len(rows))
	for _, row := range rows {
		item, err := CanonicalItemFromDB(row)
		if err != nil {
			return nil, err
		}
		items = append(items, item)
	}
	return items, nil
}
