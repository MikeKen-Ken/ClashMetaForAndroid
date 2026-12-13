package tunnel

import (
	"sort"
	"strings"
	"sync"

	"cfa/native/connectivity"
	"github.com/dlclark/regexp2"
	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
)

type SortMode int

const (
	Default SortMode = iota
	Title
	Delay
	Score
)

type Proxy struct {
	Name           string `json:"name"`
	Title          string `json:"title"`
	Subtitle       string `json:"subtitle"`
	Type           string `json:"type"`
	Delay          int    `json:"delay"`
	EffectiveDelay int    `json:"effectiveDelay"`
	EffectiveScore int    `json:"effectiveScore"`

	hasRankScore  bool
	scoredProfile connectivity.ScoreProfile
	rankScore     float64
	isNonLeaf     bool
	origIdx       int
}

type ProxyGroup struct {
	SchemaVersion      int      `json:"schemaVersion"`
	Type               string   `json:"type"`
	Now                string   `json:"now"`
	NowIsManual        bool     `json:"now-is-manual"`
	ConnectTimes       int      `json:"connectTimes"`
	MaxConnectTimes    int      `json:"maxConnectTimes"`
	DelayTestTimeoutMs int      `json:"delayTestTimeoutMs"`
	Proxies            []*Proxy `json:"proxies"`
}

const proxyGroupSchemaVersion = 1

type sortableProxyList struct {
	list []*Proxy
	less func(a, b *Proxy) bool
}

func (s *sortableProxyList) Len() int {
	return len(s.list)
}

func (s *sortableProxyList) Less(i, j int) bool {
	return s.less(s.list[i], s.list[j])
}

func (s *sortableProxyList) Swap(i, j int) {
	s.list[i], s.list[j] = s.list[j], s.list[i]
}

func QueryProxyGroupNames(excludeNotSelectable bool) []string {
	mode := tunnel.Mode()

	if mode == tunnel.Direct {
		return []string{}
	}

	gProxy := tunnel.Proxies()["GLOBAL"]
	if gProxy == nil {
		return []string{}
	}
	global, ok := gProxy.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		return []string{}
	}
	providers := global.Providers()
	if len(providers) == 0 {
		return []string{}
	}
	proxies := providers[0].Proxies()
	result := make([]string, 0, len(proxies)+1)

	if mode == tunnel.Global {
		result = append(result, "GLOBAL")
	}

	for _, p := range proxies {
		if _, ok := p.Adapter().(outboundgroup.ProxyGroup); ok {
			if !excludeNotSelectable || p.Type() == C.Selector || p.Type() == C.Fallback || p.Type() == C.URLTest {
				result = append(result, p.Name())
			}
		}
	}

	return result
}

func QueryProxyGroup(name string, sortMode SortMode, uiSubtitlePattern *regexp2.Regexp) *ProxyGroup {
	p := tunnel.Proxies()[name]

	if p == nil {
		log.Warnln("Query group `%s`: not found", name)

		return nil
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Query group `%s`: invalid type %s", name, p.Type().String())

		return nil
	}

	testURL, _ := delayTestSpec(g)
	scoreCtx := connectivity.BuildScoreContext()
	proxies := convertProxies(g.Proxies(), testURL, uiSubtitlePattern, scoreCtx, name)
	// 	proxies := collectProviders(g.Providers(), uiSubtitlePattern)

	sortProxyViewsWithContext(proxies, sortMode, g.Type(), name, scoreCtx)

	nowIsManual := false
	if manualable, ok := g.(outboundgroup.NowIsManualAble); ok {
		nowIsManual = manualable.NowIsManual()
	}
	connectTimes := 0
	maxConnectTimes := 0
	if connectable, ok := g.(outboundgroup.ConnectTimesAble); ok {
		connectTimes = connectable.ConnectTimes()
		maxConnectTimes = connectable.MaxConnectTimes()
	}

	return &ProxyGroup{
		SchemaVersion:      proxyGroupSchemaVersion,
		Type:               g.Type().String(),
		Now:                g.Now(),
		NowIsManual:        nowIsManual,
		ConnectTimes:       connectTimes,
		MaxConnectTimes:    maxConnectTimes,
		DelayTestTimeoutMs: startupGroupTimeout(g),
		Proxies:            proxies,
	}
}

// sortProxyViews applies the proxy page's display order.
//
// select 组的成员顺序是配置/用户顺序，也是默认节点的依据（默认 = 第一个）。
// 它不能被任何排序模式改动（含标题排序），否则界面看起来就像换了选中节点。
// url-test / fallback 这类自动选组才按速度（延迟 / 评分）重排：它们的成员
// 顺序本身就是测速结果。延迟数字仍然照常显示。
func sortProxyViews(proxies []*Proxy, sortMode SortMode, adapterType C.AdapterType, groupName string) {
	sortProxyViewsWithContext(proxies, sortMode, adapterType, groupName, connectivity.BuildScoreContext())
}

func sortProxyViewsWithContext(proxies []*Proxy, sortMode SortMode, adapterType C.AdapterType, groupName string, scoreCtx connectivity.ScoreContext) {
	if adapterType == C.Selector {
		return
	}

	speedSortable := shouldApplyRuntimeConnectivityOrder(adapterType)

	switch sortMode {
	case Title:
		wrapper := &sortableProxyList{
			list: proxies,
			less: func(a, b *Proxy) bool {
				return strings.Compare(a.Title, b.Title) < 0
			},
		}
		sort.Sort(wrapper)
	case Delay:
		if !speedSortable {
			return
		}
		wrapper := &sortableProxyList{
			list: proxies,
			less: func(a, b *Proxy) bool {
				return a.Delay < b.Delay
			},
		}
		sort.Sort(wrapper)
	case Score:
		if speedSortable {
			sortProxiesByConnectivityWithContext(proxies, groupName, scoreCtx)
		}
	case Default:
		// Same score order url-test / fallback walks. `now` is still the first
		// healthy member, so a dead top-score node can sit above the node in use.
		if speedSortable {
			sortProxiesByConnectivityWithContext(proxies, groupName, scoreCtx)
		}
	default:
	}
}

func PatchSelector(selector, name string) bool {
	p := tunnel.Proxies()[selector]

	if p == nil {
		log.Warnln("Patch selector `%s`: not found", selector)

		return false
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Patch selector `%s`: invalid type %s", selector, p.Type().String())

		return false
	}

	s, ok := g.(outboundgroup.SelectAble)
	if !ok {
		log.Warnln("Patch selector `%s`: invalid type %s", selector, p.Type().String())

		return false
	}

	if err := s.Set(name); err != nil {
		log.Warnln("Patch selector `%s`: %s", selector, err.Error())
		return false
	}

	log.Infoln("Patch selector %s -> %s", selector, name)

	closeConnByGroup(selector)

	return true
}

type subtitleCacheEntry struct {
	title    string
	subtitle string
}

var (
	subtitleCacheMu      sync.RWMutex
	subtitleCachePattern string
	subtitleCacheEntries map[string]subtitleCacheEntry
)

const maxSubtitleCacheEntries = 4096

func resetSubtitleCache() {
	subtitleCacheMu.Lock()
	subtitleCachePattern = ""
	subtitleCacheEntries = nil
	subtitleCacheMu.Unlock()
}

func resolveTitleAndSubtitleWithPattern(name, defaultSubtitle string, isGroup bool, uiSubtitlePattern *regexp2.Regexp, patStr string) (string, string) {
	if uiSubtitlePattern == nil || isGroup {
		return strings.TrimSpace(name), strings.TrimSpace(defaultSubtitle)
	}
	subtitleCacheMu.RLock()
	if subtitleCachePattern == patStr && subtitleCacheEntries != nil {
		if hit, ok := subtitleCacheEntries[name]; ok {
			subtitleCacheMu.RUnlock()
			return hit.title, hit.subtitle
		}
	}
	subtitleCacheMu.RUnlock()

	title := name
	subtitle := ""
	runes := []rune(name)
	match, err := uiSubtitlePattern.FindRunesMatch(runes)
	if err == nil && match != nil {
		title = string(runes[:match.Index]) + string(runes[match.Index+match.Length:])
		subtitle = string(runes[match.Index : match.Index+match.Length])
	}
	trimmedTitle := strings.TrimSpace(title)
	trimmedSub := strings.TrimSpace(subtitle)
	if trimmedSub == "" && (err != nil || match == nil) {
		trimmedSub = strings.TrimSpace(defaultSubtitle)
	}

	subtitleCacheMu.Lock()
	if subtitleCachePattern != patStr || subtitleCacheEntries == nil || len(subtitleCacheEntries) >= maxSubtitleCacheEntries {
		subtitleCachePattern = patStr
		subtitleCacheEntries = make(map[string]subtitleCacheEntry, 256)
	}
	subtitleCacheEntries[name] = subtitleCacheEntry{title: trimmedTitle, subtitle: trimmedSub}
	subtitleCacheMu.Unlock()

	return trimmedTitle, trimmedSub
}

func convertProxies(proxies []C.Proxy, testURL string, uiSubtitlePattern *regexp2.Regexp, scoreCtx connectivity.ScoreContext, groupName string) []*Proxy {
	n := len(proxies)
	if n == 0 {
		return []*Proxy{}
	}
	backing := make([]Proxy, n)
	result := make([]*Proxy, n)
	profile := connectivity.ScoreProfileForGroup(groupName)
	patStr := ""
	if uiSubtitlePattern != nil {
		patStr = uiSubtitlePattern.String()
	}

	for i, p := range proxies {
		name := p.Name()
		typeStr := p.Type().String()
		isGroup := isProxyGroupMember(p)
		title, subtitle := resolveTitleAndSubtitleWithPattern(name, typeStr, isGroup, uiSubtitlePattern, patStr)
		effDelay, effScore, rankScore := scoreCtx.EvaluateForProfile(name, profile)
		backing[i] = Proxy{
			Name:           name,
			Title:          title,
			Subtitle:       subtitle,
			Type:           typeStr,
			Delay:          int(latestProxyDelayForURL(p, testURL)),
			EffectiveDelay: effDelay,
			EffectiveScore: effScore,
			hasRankScore:   true,
			scoredProfile:  profile,
			rankScore:      rankScore,
			isNonLeaf:      isGroup || isSkipLeafProxyName(name),
			origIdx:        i,
		}
		result[i] = &backing[i]
	}
	return result
}

func collectProviders(providers []provider.ProxyProvider, uiSubtitlePattern *regexp2.Regexp) []*Proxy {
	total := 0
	for _, p := range providers {
		total += len(p.Proxies())
	}
	backing := make([]Proxy, total)
	result := make([]*Proxy, 0, total)
	scoreCtx := connectivity.BuildScoreContext()
	patStr := ""
	if uiSubtitlePattern != nil {
		patStr = uiSubtitlePattern.String()
	}

	idx := 0
	for _, p := range providers {
		testURL := p.HealthCheckURL()
		if testURL == "" {
			testURL = C.DefaultTestURL
		}
		for _, px := range p.Proxies() {
			name := px.Name()
			typeStr := px.Type().String()
			isGroup := isProxyGroupMember(px)
			title, subtitle := resolveTitleAndSubtitleWithPattern(name, typeStr, isGroup, uiSubtitlePattern, patStr)
			effDelay, effScore, rankScore := scoreCtx.EvaluateForProfile(name, connectivity.ScoreProfileDefault)
			backing[idx] = Proxy{
				Name:           name,
				Title:          title,
				Subtitle:       subtitle,
				Type:           typeStr,
				Delay:          int(latestProxyDelayForURL(px, testURL)),
				EffectiveDelay: effDelay,
				EffectiveScore: effScore,
				hasRankScore:   true,
				scoredProfile:  connectivity.ScoreProfileDefault,
				rankScore:      rankScore,
				isNonLeaf:      isGroup || isSkipLeafProxyName(name),
				origIdx:        idx,
			}
			result = append(result, &backing[idx])
			idx++
		}
	}

	return result
}

func latestProxyDelayForURL(proxy C.Proxy, testURL string) uint16 {
	const unavailableDelay = uint16(0xffff)

	if concrete, ok := proxy.(*adapter.Proxy); ok {
		if !concrete.AliveForTestUrl(testURL) {
			return unavailableDelay
		}
		delay := concrete.LastDelayForTestUrl(testURL)
		if delay == 0 {
			return unavailableDelay
		}
		return delay
	}

	var latest C.DelayHistory
	latestAlive := false
	found := false
	if state, ok := proxy.ExtraDelayHistories()[testURL]; ok {
		for _, history := range state.History {
			if !found || history.Time.After(latest.Time) {
				latest = history
				latestAlive = state.Alive
				found = true
			}
		}
	}
	if !found || !latestAlive || latest.Delay == 0 {
		return unavailableDelay
	}
	return latest.Delay
}

// QueryLeafProxyNames 返回全部叶子出站名（排除策略组与内置 DIRECT/REJECT 等）。
func QueryLeafProxyNames() []string {
	excluded := map[string]struct{}{
		"DIRECT":      {},
		"REJECT":      {},
		"REJECT-DROP": {},
		"PASS":        {},
		"COMPATIBLE":  {},
	}
	proxies := tunnel.Proxies()
	names := make([]string, 0, len(proxies))
	for name, p := range proxies {
		if _, skip := excluded[name]; skip {
			continue
		}
		if p == nil {
			continue
		}
		if _, ok := p.Adapter().(outboundgroup.ProxyGroup); ok {
			continue
		}
		names = append(names, name)
	}
	sort.Strings(names)
	return names
}
