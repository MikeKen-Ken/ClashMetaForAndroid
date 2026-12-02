package connectivity

import "sort"

type nameScoreKey struct {
	index int
	score float64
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
	if len(names) <= 1 {
		return names
	}

	keys := make([]nameScoreKey, len(names))
	for i, name := range names {
		keys[i] = nameScoreKey{
			index: i,
			score: ctx.ScoreForGroup(name, groupName),
		}
	}

	sort.SliceStable(keys, func(i, j int) bool {
		a, b := keys[i], keys[j]
		if a.score != b.score {
			return a.score > b.score
		}
		return a.index < b.index
	})

	out := make([]string, len(names))
	for i, key := range keys {
		out[i] = names[key.index]
	}
	return out
}

// CompareProxyNamesByConnectivity 先比综合分，再比原索引。
func CompareProxyNamesByConnectivity(
	nameA, nameB string,
	originalIndexA, originalIndexB int,
	ctx ScoreContext,
) int {
	scoreA := ctx.ScoreFor(nameA)
	scoreB := ctx.ScoreFor(nameB)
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
