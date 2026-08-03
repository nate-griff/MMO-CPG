package economy

import "testing"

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
