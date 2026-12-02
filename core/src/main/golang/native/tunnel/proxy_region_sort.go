package tunnel

import (
	"sort"

	"cfa/native/connectivity"
)

func sortProxiesByConnectivity(proxies []*Proxy) {
	sortProxiesByConnectivityForGroup(proxies, "")
}

func sortProxiesByConnectivityForGroup(proxies []*Proxy, groupName string) {
	sortProxiesByConnectivityWithContext(proxies, groupName, connectivity.BuildScoreContext())
}

func sortProxiesByConnectivityWithContext(proxies []*Proxy, groupName string, scoreCtx connectivity.ScoreContext) {
	if len(proxies) <= 1 {
		return
	}

	names := make([]string, len(proxies))
	for i, p := range proxies {
		names[i] = p.Name
	}
	sorted := connectivity.SortNamesWithContext(scoreCtx, names, groupName)
	indexByName := make(map[string]int, len(sorted))
	for i, name := range sorted {
		indexByName[name] = i
	}

	sort.SliceStable(proxies, func(i, j int) bool {
		return indexByName[proxies[i].Name] < indexByName[proxies[j].Name]
	})
}
