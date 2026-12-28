package catalog

import (
	"context"
	"database/sql"
	"errors"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

var ErrNotFound = errors.New("catalog: item not found")

func ForwardLookup(ctx context.Context, q *db.Queries, gameID, nativeItemID string) (db.GameItemMapping, error) {
	mapping, err := q.GetGameItemMappingByNativeID(ctx, db.GetGameItemMappingByNativeIDParams{
		GameID: gameID, NativeItemID: nativeItemID,
	})
	if errors.Is(err, sql.ErrNoRows) {
		return db.GameItemMapping{}, ErrNotFound
	}
	return mapping, err
}

func ReverseLookup(ctx context.Context, q *db.Queries, gameID, category, subcategory, material string) (db.GameItemMapping, error) {
	mapping, err := q.GetGameItemMappingByReverseKey(ctx, db.GetGameItemMappingByReverseKeyParams{
		GameID: gameID, Category: category, Subcategory: subcategory,
		Material: sql.NullString{String: material, Valid: material != ""},
	})
	if errors.Is(err, sql.ErrNoRows) {
		return db.GameItemMapping{}, ErrNotFound
	}
	return mapping, err
}
