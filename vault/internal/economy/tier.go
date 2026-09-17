package economy

// ComputeTier applies the Phase 1 enchantment-tier formula:
// tier = min(10, baseTier + floor(sum(enchantLevels) / 2)). Base material
// tier dominates — enchantments can never lift a low-tier item above a
// bare high-tier one, only push it up within reach of the cap. baseTier is
// a trusted, server-seeded value from game_item_mappings (not client
// input) and is used as-is.
//
// enchantLevels, by contrast, is client-reported and untrusted, so it is run
// through ClampEnchantLevels before being summed — see that function's doc
// comment for the two guards this applies (negative levels floored to 0, and
// each addition capped to the remaining headroom below the tier-10 ceiling,
// which is also what keeps this immune to overflow no matter how large or
// how many individual lvl values a malicious client reports).
func ComputeTier(baseTier int64, enchantLevels []int64) int64 {
	var sum int64
	for _, lvl := range ClampEnchantLevels(baseTier, enchantLevels) {
		sum += lvl
	}
	tier := baseTier + sum/2
	if tier > 10 {
		return 10
	}
	return tier
}

// ClampEnchantLevels applies, per element and in order, exactly the clamping
// ComputeTier uses internally to turn raw client-reported enchant levels into
// the values that actually contribute to a scored tier. Callers that need to
// persist a representation of an item's enchantments alongside its scored
// tier (itemsimport.go's tags_json, at the time of writing) must clamp
// through this function rather than storing the raw levels, so the stored
// representation always matches what was actually scored (issue #109) —
// without it, two imports of "the same" absurdly-over-enchanted item could
// produce different tags_json strings even though ComputeTier scores them
// identically, breaking GetStoredItemByOwnerAndShape's stacking-equality
// check.
//
// The returned slice has exactly len(enchantLevels) entries, aligned
// index-for-index with the input, so a caller can zip it back up against
// whatever per-enchantment metadata (an id, say) it is building tags from.
//
// The two guards, applied in order per element:
//
//   - Each lvl is floored to max(0, lvl). A negative enchantment level is
//     nonsensical on its own terms (Minecraft enchantments don't have
//     negative levels), and flooring at the source means the running sum
//     can never go negative — which means ComputeTier's result can never
//     drop below baseTier. Without this, a negative lvl (or list of them)
//     could drive the scored tier negative, bypassing
//     evaluateEligibility's item.Tier > rule.MaxTier check entirely, since a
//     negative tier is always <= any real MaxTier.
//   - The running sum only ever accumulates up to capRemainder, the exact
//     amount still needed to push baseTier+sum/2 to the cap of 10 (twice the
//     tier points left below the cap). ComputeTier's result is capped at 10
//     regardless of how high sum climbs, so once sum reaches capRemainder
//     every further contribution is redundant and clamps to 0. Clamping
//     each element to the remaining headroom (capRemainder-sum) before
//     adding it, rather than summing everything and checking for overflow
//     after the fact, keeps sum a hard ceiling of capRemainder (a small,
//     baseTier-bounded number) that can never approach — let alone
//     overflow — int64's range.
func ClampEnchantLevels(baseTier int64, enchantLevels []int64) []int64 {
	capRemainder := (10 - baseTier) * 2
	if capRemainder < 0 {
		capRemainder = 0
	}
	clamped := make([]int64, len(enchantLevels))
	var sum int64
	for i, lvl := range enchantLevels {
		switch {
		case lvl <= 0:
			lvl = 0
		case sum >= capRemainder:
			lvl = 0
		default:
			if headroom := capRemainder - sum; lvl > headroom {
				lvl = headroom
			}
			sum += lvl
		}
		clamped[i] = lvl
	}
	return clamped
}
