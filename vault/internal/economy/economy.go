package economy

import (
	"math"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// BandCost returns the coin cost of purchasing the given 1-indexed
// expansion band under cfg's pricing curve:
// cost(band) = round(baseCost * (1 + growthPercent/100)^(band-1)).
func BandCost(cfg db.EconomyConfig, band int64) int64 {
	growth := 1 + float64(cfg.BandGrowthPercent)/100
	cost := float64(cfg.BandBaseCost) * math.Pow(growth, float64(band-1))
	if cost > float64(math.MaxInt64) {
		return math.MaxInt64
	}
	return int64(math.Round(cost))
}

// NextBandCost derives which band a player at currentSlots would be buying
// next, and its cost. atMax is true once currentSlots has already reached
// cfg.MaxSlots, in which case band and cost are zero and no purchase should
// be offered or accepted.
func NextBandCost(cfg db.EconomyConfig, currentSlots int64) (band int64, cost int64, atMax bool) {
	if currentSlots >= cfg.MaxSlots {
		return 0, 0, true
	}
	band = (currentSlots-cfg.StartingSlots)/cfg.SlotsPerBand + 1
	if band < 1 {
		band = 1
	}
	return band, BandCost(cfg, band), false
}

// HasCapacity reports whether a vault with the given slot count still has
// room for one more distinct CanonicalItem row.
func HasCapacity(used, slots int64) bool {
	return used < slots
}
