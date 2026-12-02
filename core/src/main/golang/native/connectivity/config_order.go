package connectivity

import (
	"sort"
	"strings"

	"github.com/metacubex/mihomo/config"
)

func proxyNameFromMapping(item map[string]any) string {
	if item == nil {
		return ""
	}
	name, _ := item["name"].(string)
	return name
}

func sortProxyMappingsWithContext(ctx ScoreContext, proxies []map[string]any) {
	if len(proxies) <= 1 {
		return
	}
	names := make([]string, len(proxies))
	for i, item := range proxies {
		names[i] = proxyNameFromMapping(item)
	}
	sorted := SortNamesWithContext(ctx, names, "")
	indexByName := make(map[string]int, len(sorted))
	for i, name := range sorted {
		indexByName[name] = i
	}
	sort.SliceStable(proxies, func(i, j int) bool {
		ni := proxyNameFromMapping(proxies[i])
		nj := proxyNameFromMapping(proxies[j])
		return indexByName[ni] < indexByName[nj]
	})
}

func shouldApplyConnectivityOrder(group map[string]any) bool {
	if group == nil {
		return false
	}
	raw, _ := group["type"].(string)
	switch strings.ToLower(raw) {
	case "url-test", "fallback":
		return true
	default:
		return false
	}
}

func sortGroupProxiesField(group map[string]any) {
	sortGroupProxiesFieldWithContext(BuildScoreContext(), group)
}

func sortGroupProxiesFieldWithContext(ctx ScoreContext, group map[string]any) {
	if !shouldApplyConnectivityOrder(group) {
		return
	}
	groupName, _ := group["name"].(string)
	raw, ok := group["proxies"]
	if !ok || raw == nil {
		return
	}
	switch list := raw.(type) {
	case []any:
		names := make([]string, 0, len(list))
		for _, item := range list {
			name, ok := item.(string)
			if !ok || name == "" {
				continue
			}
			names = append(names, name)
		}
		if len(names) <= 1 {
			return
		}
		sorted := SortNamesWithContext(ctx, names, groupName)
		out := make([]any, len(sorted))
		for i, name := range sorted {
			out[i] = name
		}
		group["proxies"] = out
	case []string:
		if len(list) <= 1 {
			return
		}
		group["proxies"] = SortNamesWithContext(ctx, list, groupName)
	}
}

// ApplyProxyOrderToRawConfig 在配置加载/重载前按联通评分重排 proxies 与自动选组的 proxies 列表。
func ApplyProxyOrderToRawConfig(cfg *config.RawConfig) {
	if cfg == nil {
		return
	}
	ctx := BuildScoreContext()
	if len(cfg.Proxy) > 1 {
		sortProxyMappingsWithContext(ctx, cfg.Proxy)
	}
	for _, group := range cfg.ProxyGroup {
		if group != nil {
			sortGroupProxiesFieldWithContext(ctx, group)
		}
	}
}

// ApplyManualProxyOrderToRawConfig 在用户手动完成延迟测试后，按最新联通评分重排
// 自动选组（url-test / fallback）的 proxies 列表。
//
// 选择组（select / selector）必须保持配置顺序：它们的默认节点就是列表第一项，
// 重排会让实际生效节点从 DIRECT 变成别的成员（例如 Direct 组变成 Auto）。
// 这只改变生成的运行时配置；订阅/配置源文件保持不变。
func ApplyManualProxyOrderToRawConfig(cfg *config.RawConfig) {
	ApplyProxyOrderToRawConfig(cfg)
}
