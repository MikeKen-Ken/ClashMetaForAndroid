package tunnel

import (
	"slices"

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

	profile := connectivity.ScoreProfileForGroup(groupName)
	for i, p := range proxies {
		p.origIdx = i
		if !p.hasRankScore || p.scoredProfile != profile {
			p.rankScore = scoreCtx.ScoreForProfile(p.Name, profile)
			p.isNonLeaf = isSkipLeafProxyName(p.Name) || isRegisteredGroupName(p.Name)
			p.scoredProfile = profile
			p.hasRankScore = true
		}
	}

	slices.SortFunc(proxies, func(a, b *Proxy) int {
		if a.isNonLeaf != b.isNonLeaf {
			if a.isNonLeaf {
				return 1
			}
			return -1
		}
		if a.rankScore != b.rankScore {
			if a.rankScore > b.rankScore {
				return -1
			}
			return 1
		}
		if a.origIdx < b.origIdx {
			return -1
		}
		if a.origIdx > b.origIdx {
			return 1
		}
		return 0
	})
}
