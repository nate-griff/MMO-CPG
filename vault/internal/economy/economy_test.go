package economy

import (
	"math"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func testConfig() db.EconomyConfig {
	return db.EconomyConfig{
		StartingSlots:     25,
		SlotsPerBand:      5,
		BandBaseCost:      50,
		BandGrowthPercent: 15,
		MaxSlots:          1000,
	}
}

func TestBandCostMatchesVerifiedCurve(t *testing.T) {
	cfg := testConfig()
	// Verified by running the formula during planning, not hand-computed:
	// 50, 57, 66, 76, 87, 101, 116, 133, 153, 176.
	want := []int64{50, 57, 66, 76, 87, 101, 116, 133, 153, 176}
	for i, w := range want {
		band := int64(i + 1)
		if got := BandCost(cfg, band); got != w {
			t.Errorf("BandCost(band=%d) = %d, want %d", band, got, w)
		}
	}
}

func TestBandCostSaturatesInsteadOfOverflowingNegative(t *testing.T) {
	cfg := testConfig() // default growth: 15% per band

	got := BandCost(cfg, 10000)
	if got != math.MaxInt64 {
		t.Errorf("BandCost(band=10000) = %d, want %d (saturated, not a negative overflow)", got, int64(math.MaxInt64))
	}
	if got < 0 {
		t.Fatalf("BandCost(band=10000) = %d is negative; overflow guard failed", got)
	}
}

// A curve that lands on exactly 2^63 is the first value that no longer fits.
func TestBandCostSaturatesAtTheFirstValueThatDoesNotFit(t *testing.T) {
	cfg := testConfig()
	cfg.BandBaseCost = 1
	cfg.BandGrowthPercent = 100

	if got := BandCost(cfg, 63); got != 1<<62 {
		t.Errorf("BandCost(band=63) = %d, want %d", got, int64(1<<62))
	}
	if got := BandCost(cfg, 64); got != math.MaxInt64 {
		t.Errorf("BandCost(band=64) = %d, want %d", got, int64(math.MaxInt64))
	}
}

func TestNextBandCostDerivesBandFromCurrentSlots(t *testing.T) {
	cfg := testConfig()

	band, cost, atMax := NextBandCost(cfg, 25) // fresh player, starting slots
	if atMax {
		t.Fatal("expected atMax=false at starting slots")
	}
	if band != 1 || cost != 50 {
		t.Errorf("band=%d cost=%d, want band=1 cost=50", band, cost)
	}

	band, cost, atMax = NextBandCost(cfg, 30) // one band already purchased
	if atMax {
		t.Fatal("expected atMax=false")
	}
	if band != 2 || cost != 57 {
		t.Errorf("band=%d cost=%d, want band=2 cost=57", band, cost)
	}
}

func TestNextBandCostClampsBandToOneWhenStartingSlotsExceedsCurrent(t *testing.T) {
	cfg := testConfig()
	cfg.StartingSlots = 100 // admin raised starting_slots above this player's current capacity

	band, cost, atMax := NextBandCost(cfg, 25)
	if atMax {
		t.Fatal("expected atMax=false")
	}
	if band != 1 {
		t.Errorf("band = %d, want 1 (clamped, not negative)", band)
	}
	wantCost := BandCost(cfg, 1)
	if cost != wantCost {
		t.Errorf("cost = %d, want %d (base cost, not a discount)", cost, wantCost)
	}
}

func TestNextBandCostReportsAtMax(t *testing.T) {
	cfg := testConfig()
	_, _, atMax := NextBandCost(cfg, cfg.MaxSlots)
	if !atMax {
		t.Fatal("expected atMax=true when currentSlots == MaxSlots")
	}
	_, _, atMax = NextBandCost(cfg, cfg.MaxSlots+5)
	if !atMax {
		t.Fatal("expected atMax=true when currentSlots exceeds MaxSlots")
	}
}

func TestHasCapacity(t *testing.T) {
	cases := []struct {
		used, slots int64
		want        bool
	}{
		{used: 0, slots: 25, want: true},
		{used: 24, slots: 25, want: true},
		{used: 25, slots: 25, want: false},
		{used: 26, slots: 25, want: false},
	}
	for _, c := range cases {
		if got := HasCapacity(c.used, c.slots); got != c.want {
			t.Errorf("HasCapacity(used=%d, slots=%d) = %v, want %v", c.used, c.slots, got, c.want)
		}
	}
}

// TestSafeMultiplyReturnsProductForNormalValues pins the ordinary case: a
// realistic shop price times a realistic quantity must round-trip exactly
// with ok=true, the same as plain a*b would -- SafeMultiply must not be
// overly conservative and reject values that never come close to overflowing.
func TestSafeMultiplyReturnsProductForNormalValues(t *testing.T) {
	cases := []struct{ a, b, want int64 }{
		{a: 7, b: 5, want: 35},
		{a: 0, b: 1_000_000_000_000, want: 0},
		{a: 1_000_000_000_000, b: 0, want: 0},
		{a: -3, b: 4, want: -12},
	}
	for _, c := range cases {
		got, ok := SafeMultiply(c.a, c.b)
		if !ok {
			t.Errorf("SafeMultiply(%d, %d) reported overflow, want ok=true", c.a, c.b)
		}
		if got != c.want {
			t.Errorf("SafeMultiply(%d, %d) = %d, want %d", c.a, c.b, got, c.want)
		}
	}
}

// TestSafeMultiplyDetectsOverflow reproduces issue #61's exact repro values
// (Coal's buy_price of 7 against the overflowing quantity the report used)
// to confirm the multiplication that used to wrap to a negative "cost" is
// now caught instead.
func TestSafeMultiplyDetectsOverflow(t *testing.T) {
	cases := []struct{ a, b int64 }{
		{a: 7, b: 1_400_000_000_000_000_000},
		{a: math.MaxInt64, b: 2},
		{a: math.MinInt64, b: -1},
		// The operand order Go's own division semantics make blind to a naive
		// "divide back and compare" check: MinInt64 / -1 is defined to wrap
		// back to MinInt64 rather than overflow again, so with a=-1 this pair
		// silently round-tripped as "ok" before mulOverflows64 special-cased
		// it explicitly.
		{a: -1, b: math.MinInt64},
	}
	for _, c := range cases {
		got, ok := SafeMultiply(c.a, c.b)
		if ok {
			t.Errorf("SafeMultiply(%d, %d) = %d, ok=true; want overflow detected", c.a, c.b, got)
		}
	}
}

// TestSafeAddReturnsSumForNormalValues mirrors
// TestSafeMultiplyReturnsProductForNormalValues for addition.
func TestSafeAddReturnsSumForNormalValues(t *testing.T) {
	cases := []struct{ a, b, want int64 }{
		{a: 10, b: 6, want: 16},
		{a: 0, b: 0, want: 0},
		{a: -5, b: 3, want: -2},
	}
	for _, c := range cases {
		got, ok := SafeAdd(c.a, c.b)
		if !ok {
			t.Errorf("SafeAdd(%d, %d) reported overflow, want ok=true", c.a, c.b)
		}
		if got != c.want {
			t.Errorf("SafeAdd(%d, %d) = %d, want %d", c.a, c.b, got, c.want)
		}
	}
}

// TestSafeAddDetectsOverflow covers issue #64's stacking-add overflow: two
// large stack quantities that would sum past math.MaxInt64 must be reported
// as an overflow, not silently wrapped to a negative stored quantity.
func TestSafeAddDetectsOverflow(t *testing.T) {
	cases := []struct{ a, b int64 }{
		{a: math.MaxInt64, b: 1},
		{a: math.MaxInt64 - 1, b: 2},
		{a: math.MinInt64, b: -1},
	}
	for _, c := range cases {
		got, ok := SafeAdd(c.a, c.b)
		if ok {
			t.Errorf("SafeAdd(%d, %d) = %d, ok=true; want overflow detected", c.a, c.b, got)
		}
	}
}
