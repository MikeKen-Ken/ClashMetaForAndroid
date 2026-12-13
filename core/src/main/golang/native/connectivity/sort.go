package connectivity

import "slices"

type nameScoreKey struct {
	index int
	score float64
}

// IsBuiltinPolicyName reports whether name is a Mihomo built-in policy keyword.
func IsBuiltinPolicyName(name string) bool {
	switch name {
	case "DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE":
		return true
	default:
		return false
	}
}

// SortNamesByConnectivity 全局按惩罚有效延迟综合分降序，相同时保留原顺序。
func SortNamesByConnectivity(names []string) []string {
	return SortNamesByConnectivityForGroup(names, "")
}

// SortNamesByConnectivityForGroup 按策略组差异化评分降序排序（Auto/Google/Download-Auto）。
func SortNamesByConnectivityForGroup(names []string, groupName string) []string {
	if len(names) <= 1 {
		return names
	}
	return SortNamesWithContext(BuildScoreContext(), names, groupName)
}

// SortNamesWithContext 复用预构建的 ScoreContext 对节点名称降序排序，避免多组重复扫描统计。
func SortNamesWithContext(ctx ScoreContext, names []string, groupName string) []string {
	return SortNamesWithPinnedNonLeaves(ctx, names, groupName, IsBuiltinPolicyName)
}

// SortNamesWithPinnedNonLeaves sorts leaf proxy names by connectivity score descending
// while keeping nested policy groups (e.g. Auto fallback at the tail of Download-Auto)
// and built-in policies pinned at the end in their original relative order.
func SortNamesWithPinnedNonLeaves(
	ctx ScoreContext,
	names []string,
	groupName string,
	isNonLeaf func(string) bool,
) []string {
	if len(names) <= 1 {
		return names
	}

	profile := ScoreProfileForGroup(groupName)
	keys := make([]nameScoreKey, 0, len(names))
	var pinned []string
	for i, name := range names {
		if isNonLeaf != nil && isNonLeaf(name) {
			pinned = append(pinned, name)
			continue
		}
		keys = append(keys, nameScoreKey{
			index: i,
			score: ctx.ScoreForProfile(name, profile),
		})
	}

	if len(keys) > 1 {
		slices.SortFunc(keys, func(a, b nameScoreKey) int {
			if a.score != b.score {
				if a.score > b.score {
					return -1
				}
				return 1
			}
			if a.index < b.index {
				return -1
			}
			if a.index > b.index {
				return 1
			}
			return 0
		})
	}

	out := make([]string, 0, len(names))
	for _, key := range keys {
		out = append(out, names[key.index])
	}
	out = append(out, pinned...)
	return out
}

// CompareProxyNamesByConnectivity 先比综合分，再比原索引。
func CompareProxyNamesByConnectivity(
	nameA, nameB string,
	originalIndexA, originalIndexB int,
	ctx ScoreContext,
) int {
	scoreA := ctx.ScoreForProfile(nameA, ScoreProfileDefault)
	scoreB := ctx.ScoreForProfile(nameB, ScoreProfileDefault)
	if scoreA != scoreB {
		if scoreA > scoreB {
			return -1
		}
		return 1
	}
	if originalIndexA < originalIndexB {
		return -1
	}
	if originalIndexA > originalIndexB {
		return 1
	}
	return 0
}
