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
