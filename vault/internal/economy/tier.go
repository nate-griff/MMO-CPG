package economy

// ComputeTier applies the Phase 1 enchantment-tier formula:
// tier = min(10, baseTier + floor(sum(enchantLevels) / 2)). Base material
// tier dominates — enchantments can never lift a low-tier item above a
// bare high-tier one, only push it up within reach of the cap. baseTier is
// a trusted, server-seeded value from game_item_mappings (not client
// input) and is used as-is.
//
// enchantLevels, by contrast, is client-reported and untrusted, so it gets
// two guards before it can affect the result:
//
//   - Each individual lvl is clamped to max(0, lvl) before it is added to
//     the running sum. A negative enchantment level is nonsensical on its
//     own terms (Minecraft enchantments don't have negative levels), and
//     clamping at the source means sum can never go negative — which means
//     tier can never drop below baseTier. Without this, a negative lvl (or
//     list of them) could drive tier negative, which then bypasses
//     evaluateEligibility's item.Tier > rule.MaxTier check entirely, since a
//     negative tier is always <= any real MaxTier.
//   - sum only ever accumulates up to capRemainder, the exact amount still
//     needed to push baseTier+sum/2 to the cap of 10 (twice the tier points
//     left below the cap). tier is capped at 10 regardless of how high sum
//     climbs, so once sum reaches capRemainder the result is already
//     pinned — every further addition is redundant. Rather than summing
//     everything and checking for overflow after the fact, each addition is
//     itself clamped to the remaining headroom (capRemainder-sum) before
//     being added, so sum is a hard ceiling of capRemainder (a small,
//     baseTier-bounded number) and can never approach — let alone
//     overflow — int64's range, no matter how large or how many individual
//     lvl values a malicious client reports.
func ComputeTier(baseTier int64, enchantLevels []int64) int64 {
	capRemainder := (10 - baseTier) * 2
	if capRemainder < 0 {
		capRemainder = 0
	}
	var sum int64
	for _, lvl := range enchantLevels {
		if lvl <= 0 {
			continue
		}
		if sum >= capRemainder {
			break
		}
		if headroom := capRemainder - sum; lvl > headroom {
			lvl = headroom
		}
		sum += lvl
	}
	tier := baseTier + sum/2
	if tier > 10 {
		return 10
	}
	return tier
}
