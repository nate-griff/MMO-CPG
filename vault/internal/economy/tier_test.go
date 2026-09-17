package economy

import (
	"math"
	"testing"
)

func TestComputeTierNoEnchantmentsReturnsBaseTier(t *testing.T) {
	if got := ComputeTier(4, nil); got != 4 {
		t.Errorf("ComputeTier(4, nil) = %d, want 4", got)
	}
}

func TestComputeTierSumsEnchantLevelsAtHalfWeight(t *testing.T) {
	// Sharpness V + Unbreaking III: levels sum to 8, floor(8/2) = 4.
	// Using baseTier=4 so result is 4+4=8, well under the cap of 10.
	if got := ComputeTier(4, []int64{5, 3}); got != 8 {
		t.Errorf("ComputeTier(4, [5,3]) = %d, want 8", got)
	}
}

func TestComputeTierCapsAtTen(t *testing.T) {
	if got := ComputeTier(9, []int64{5, 5, 5}); got != 10 {
		t.Errorf("ComputeTier(9, [5,5,5]) = %d, want 10 (capped)", got)
	}
}

func TestComputeTierOddSumFloorsDown(t *testing.T) {
	// A single Sharpness I: floor(1/2) = 0, no bump.
	if got := ComputeTier(1, []int64{1}); got != 1 {
		t.Errorf("ComputeTier(1, [1]) = %d, want 1", got)
	}
}

// TestComputeTierSingleNegativeLevelClampsToZero pins the security-relevant
// half of the fix: enchantLevels is client-reported, and a negative level (on
// its own or in a list) must not drive tier below baseTier -- a negative tier
// would otherwise sail past evaluateEligibility's item.Tier > rule.MaxTier
// check for every rule, since a negative number is always <= any real
// MaxTier.
func TestComputeTierSingleNegativeLevelClampsToZero(t *testing.T) {
	if got := ComputeTier(4, []int64{-100}); got != 4 {
		t.Errorf("ComputeTier(4, [-100]) = %d, want 4 (negative level contributes nothing, never drops below baseTier)", got)
	}
}

// TestComputeTierMixedNegativeAndPositiveLevels proves the clamp is
// per-element (max(0, lvl) before adding), not a single guard on the final
// sum: the negative entry must contribute exactly 0, not cancel out or
// otherwise perturb the positive entry's contribution.
func TestComputeTierMixedNegativeAndPositiveLevels(t *testing.T) {
	// -100 clamps to 0 and contributes nothing; only +5 counts: floor(5/2)=2.
	if got := ComputeTier(4, []int64{-100, 5}); got != 6 {
		t.Errorf("ComputeTier(4, [-100, 5]) = %d, want 6", got)
	}
}

// TestComputeTierNeverDropsBelowBaseTierUnderManyNegativeLevels covers an
// import/heartbeat attempt with several deeply negative enchantment levels
// trying to sneak a high-tier item's effective tier down to slip under a low
// rule.MaxTier: every one of them must clamp to 0 individually, leaving tier
// pinned at baseTier no matter how many or how negative the reported levels
// are.
func TestComputeTierNeverDropsBelowBaseTierUnderManyNegativeLevels(t *testing.T) {
	if got := ComputeTier(1, []int64{-1, -2, -3, -1_000_000, math.MinInt64}); got != 1 {
		t.Errorf("ComputeTier(1, [...negatives incl. MinInt64]) = %d, want 1 (never below baseTier)", got)
	}
}

// TestComputeTierLargeSumCapsAtTenWithoutOverflow probes the overflow
// boundary directly: naively summing three math.MaxInt64 values would wrap
// int64 on the second addition alone (0+MaxInt64 is fine, but MaxInt64+MaxInt64
// overflows), potentially landing on a garbage (even negative) tier instead
// of the correct capped 10. The saturating early-exit must stop accumulating
// once the running sum already guarantees the cap, before that second
// addition is ever attempted.
func TestComputeTierLargeSumCapsAtTenWithoutOverflow(t *testing.T) {
	big := int64(math.MaxInt64)
	if got := ComputeTier(1, []int64{big, big, big}); got != 10 {
		t.Errorf("ComputeTier(1, [MaxInt64, MaxInt64, MaxInt64]) = %d, want 10 (capped, no overflow)", got)
	}
}

// TestComputeTierSingleLevelNearInt64MaxCapsAtTen covers the single-huge-value
// case on its own, independent of accumulation across multiple entries.
func TestComputeTierSingleLevelNearInt64MaxCapsAtTen(t *testing.T) {
	if got := ComputeTier(9, []int64{math.MaxInt64}); got != 10 {
		t.Errorf("ComputeTier(9, [MaxInt64]) = %d, want 10", got)
	}
}

// TestComputeTierManySmallLevelsAtThresholdCapsExactly checks the boundary of
// the saturating loop with ordinary-sized values rather than extreme ones:
// baseTier=1 needs sum>=18 to reach the cap of 10, so exactly 18 Sharpness-I
// levels (18 x 1) must land precisely on 10, matching the uncapped formula's
// own arithmetic rather than an off-by-one in the early-exit condition.
func TestComputeTierManySmallLevelsAtThresholdCapsExactly(t *testing.T) {
	levels := make([]int64, 18)
	for i := range levels {
		levels[i] = 1
	}
	if got := ComputeTier(1, levels); got != 10 {
		t.Errorf("ComputeTier(1, 18x[1]) = %d, want 10 (exactly at the cap threshold)", got)
	}
	// One level short of the threshold must NOT yet be capped, confirming the
	// early-exit doesn't trigger a step early.
	if got := ComputeTier(1, levels[:17]); got != 9 {
		t.Errorf("ComputeTier(1, 17x[1]) = %d, want 9 (floor(17/2)=8, 1+8=9, just under the cap)", got)
	}
}

// TestClampEnchantLevelsPreservesLengthAndOrder pins the contract callers
// like itemsimport.go depend on: one clamped output per input, aligned
// index-for-index, so a caller can zip the result back up against
// per-enchantment metadata (an id) it's building tags from.
func TestClampEnchantLevelsPreservesLengthAndOrder(t *testing.T) {
	got := ClampEnchantLevels(4, []int64{2, 3, 1})
	want := []int64{2, 3, 1}
	if len(got) != len(want) {
		t.Fatalf("ClampEnchantLevels(4, [2,3,1]) has length %d, want %d", len(got), len(want))
	}
	for i := range want {
		if got[i] != want[i] {
			t.Errorf("ClampEnchantLevels(4, [2,3,1])[%d] = %d, want %d (well under headroom, no clamping expected)", i, got[i], want[i])
		}
	}
}

// TestClampEnchantLevelsFloorsNegativesToZero mirrors
// TestComputeTierSingleNegativeLevelClampsToZero at the per-element level.
func TestClampEnchantLevelsFloorsNegativesToZero(t *testing.T) {
	got := ClampEnchantLevels(4, []int64{-100})
	if len(got) != 1 || got[0] != 0 {
		t.Errorf("ClampEnchantLevels(4, [-100]) = %v, want [0]", got)
	}
}

// TestClampEnchantLevelsCapsLaterElementsToRemainingHeadroom is the direct
// regression test for issue #109: it pins the exact scenario
// TestImportMintsCanonicalItemWithComputedTier exercises at the HTTP layer
// (baseTier 7, sharpness 5 + unbreaking 3 -- tier caps at 10) but asserts on
// the per-element clamped values themselves. capRemainder = (10-7)*2 = 6:
// sharpness's 5 fits entirely within that headroom and is returned
// unchanged, but unbreaking's 3 only has 1 of headroom left (6-5) and must
// clamp down to 1 -- exactly the value itemsimport.go must persist into
// tags_json instead of the raw reported 3, so the stored tag matches what
// ComputeTier actually scored.
func TestClampEnchantLevelsCapsLaterElementsToRemainingHeadroom(t *testing.T) {
	got := ClampEnchantLevels(7, []int64{5, 3})
	want := []int64{5, 1}
	if len(got) != len(want) || got[0] != want[0] || got[1] != want[1] {
		t.Fatalf("ClampEnchantLevels(7, [5,3]) = %v, want %v", got, want)
	}
}

// TestClampEnchantLevelsZeroesElementsPastCapAndNeverOverflows is
// ClampEnchantLevels' counterpart to
// TestComputeTierLargeSumCapsAtTenWithoutOverflow: once the running sum
// already reaches capRemainder, every further element must clamp to exactly
// 0 (not merely "small"), and summing the result must reproduce ComputeTier's
// own capped-at-10 result without ever overflowing int64.
func TestClampEnchantLevelsZeroesElementsPastCapAndNeverOverflows(t *testing.T) {
	big := int64(math.MaxInt64)
	got := ClampEnchantLevels(1, []int64{big, big, big})
	if len(got) != 3 {
		t.Fatalf("expected 3 clamped values, got %d: %v", len(got), got)
	}
	if got[0] != 18 {
		t.Errorf("ClampEnchantLevels(1, [MaxInt64,...])[0] = %d, want 18 (capRemainder for baseTier=1)", got[0])
	}
	if got[1] != 0 || got[2] != 0 {
		t.Errorf("ClampEnchantLevels(1, [MaxInt64,...])[1:] = %v, want [0 0] (sum already at capRemainder)", got[1:])
	}
	var sum int64
	for _, lvl := range got {
		sum += lvl
	}
	if tier := int64(1) + sum/2; tier != 10 {
		t.Errorf("re-deriving ComputeTier from the clamped values gave tier %d, want 10", tier)
	}
}
