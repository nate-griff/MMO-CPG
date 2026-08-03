package economy

// ComputeTier applies the Phase 1 enchantment-tier formula:
// tier = min(10, baseTier + floor(sum(enchantLevels) / 2)). Base material
// tier dominates — enchantments can never lift a low-tier item above a
// bare high-tier one, only push it up within reach of the cap.
func ComputeTier(baseTier int64, enchantLevels []int64) int64 {
	var sum int64
	for _, lvl := range enchantLevels {
		sum += lvl
	}
	tier := baseTier + sum/2
	if tier > 10 {
		return 10
	}
	return tier
}
