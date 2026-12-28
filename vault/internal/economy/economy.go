package economy

import (
	"math"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// mulOverflows64 is math.MinInt64's second-worst enemy: Go defines integer
// division so that math.MinInt64 / -1 wraps back around to math.MinInt64
// instead of panicking or producing the mathematically correct 2^63. That
// makes the standard "divide back and compare" overflow check below blind to
// exactly one pair of inputs -- whichever operand order puts math.MinInt64 on
// the side that ends up as the divisor. Checked explicitly, independent of
// operand order, before that check ever runs.
func mulOverflows64(a, b int64) bool {
	return (a == -1 && b == math.MinInt64) || (b == -1 && a == math.MinInt64)
}

// BandCost returns the coin cost of purchasing the given 1-indexed
// expansion band under cfg's pricing curve:
// cost(band) = round(baseCost * (1 + growthPercent/100)^(band-1)).
func BandCost(cfg db.EconomyConfig, band int64) int64 {
	growth := 1 + float64(cfg.BandGrowthPercent)/100
	cost := float64(cfg.BandBaseCost) * math.Pow(growth, float64(band-1))
	// >=, not >: float64(math.MaxInt64) rounds up to exactly 2^63, which is
	// itself one past the largest int64.
	if cost >= float64(math.MaxInt64) {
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

// MaxTradeQuantity is the ceiling on any quantity a client can supply in a
// single Buy, Sell, SellDirect, or Import-item request (see shop.go and
// itemsimport.go). It is comfortably above anything a real inventory (36
// slots * 64 max stack size) could ever produce in one request, and
// comfortably below where price * quantity could threaten int64 overflow for
// any price value reachable through the seeded or admin-edited shop data
// (issues #61, #62, #64). It is not, by itself, a substitute for the
// overflow-checked arithmetic below -- AdminShopHandler.Replace lets prices
// be set arbitrarily high with no upper bound of its own, so a handler must
// not trust that a bounded quantity times an unbounded price stays small.
const MaxTradeQuantity int64 = 10_000

// SafeMultiply multiplies a and b, reporting ok=false instead of a silently
// wrapped result when the multiplication overflows int64. Used everywhere a
// client-supplied quantity is turned into a currency amount (Buy's cost,
// SellDirect's payout), independent of the MaxTradeQuantity ceiling, because
// that ceiling alone assumes shop prices stay small.
func SafeMultiply(a, b int64) (result int64, ok bool) {
	if a == 0 || b == 0 {
		return 0, true
	}
	if mulOverflows64(a, b) {
		return 0, false
	}
	result = a * b
	return result, result/a == b
}

// SafeAdd adds a and b, reporting ok=false instead of a silently wrapped
// result when the addition overflows int64. Used as a defensive backstop on
// the stacking add in itemsimport.go's importOne (issue #64) -- the per-item
// MaxTradeQuantity ceiling should make an overflow here unreachable in
// practice, so a caller should treat ok=false as a genuine invariant
// violation rather than a normal rejection path.
func SafeAdd(a, b int64) (result int64, ok bool) {
	result = a + b
	if (b > 0 && result < a) || (b < 0 && result > a) {
		return 0, false
	}
	return result, true
}
