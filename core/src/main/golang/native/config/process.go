package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"slices"
	"strings"
	"sync"

	"github.com/dlclark/regexp2"

	"cfa/native/common"
	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/adapter/provider"
	"github.com/metacubex/mihomo/common/orderedmap"
	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	T "github.com/metacubex/mihomo/tunnel"
)

var processors = []processor{
	pureProcessor(patchExternalController), // must before patchOverride, so we only apply ExternalController in Override settings
	pureProcessor(patchOverride),
	pureProcessor(patchTailscaleOverride),
	pureProcessor(patchTemporaryRules), // must run before direct/global mode replaces the rule list
	patchProxyAdsBlockWithMeta,         // must run before direct/global/offline overrides so mode overrides keep only their MATCH rule
	patchDirectGlobalFromSessionWithMeta,
	patchProxyGroupTimeoutWithMeta,
	pureProcessor(patchGeneral),
	pureProcessor(patchProfile),
	pureProcessor(patchDns),
	pureProcessor(patchTun),
	pureProcessor(patchListeners),
	pureProcessor(patchProviders),
	pureProcessor(validConfig),
}

var processMu sync.Mutex

// ProcessedConfigMeta holds runtime singleton state derived by process() so
// read-only callers (queryRuntimeYamlByProfile, FetchAndValid) stay pure and
// mutations are applied only after Parse succeeds in loadRawConfig.
type ProcessedConfigMeta struct {
	ProfileDir               string
	NonProxyMode             bool
	HealthCheckWorkerLimit   int
	HasProxyAdsRuleIdxUpdate bool
	ProxyAdsRuleIdx          *int
}

type processor func(cfg *config.RawConfig, profileDir string, meta *ProcessedConfigMeta) error

func pureProcessor(fn func(cfg *config.RawConfig, profileDir string) error) processor {
	return func(cfg *config.RawConfig, profileDir string, _ *ProcessedConfigMeta) error {
		return fn(cfg, profileDir)
	}
}

const (
	proxyAdsBlockRule   = "RULE-SET,ads,REJECT"
	proxyAdsNsPolicyKey = "rule-set:ads"
)

// 关闭「代理广告拦截」时按 profileDir 记录被移除的规则位置，再次开启时按原顺序写回（同进程内有效，互不串台）。
var (
	savedProxyAdsRuleMu  sync.Mutex
	savedProxyAdsRuleIdx = map[string]int{}
)

func getSavedProxyAdsRuleIdx(profileDir string) *int {
	key := filepath.Clean(profileDir)
	savedProxyAdsRuleMu.Lock()
	defer savedProxyAdsRuleMu.Unlock()
	v, ok := savedProxyAdsRuleIdx[key]
	if !ok {
		return nil
	}
	return &v
}

func setSavedProxyAdsRuleIdx(profileDir string, idx *int) {
	key := filepath.Clean(profileDir)
	savedProxyAdsRuleMu.Lock()
	defer savedProxyAdsRuleMu.Unlock()
	if idx == nil {
		delete(savedProxyAdsRuleIdx, key)
		return
	}
	savedProxyAdsRuleIdx[key] = *idx
}

type overrideProxyAdsBlock struct {
	ProxyAdsBlock *bool `json:"proxy-ads-block"`
}

var legacyHiddenOverrideKeys = map[string]struct{}{
	// 旧“覆写设置”页面已隐藏的监听端口相关项，避免历史 override 继续污染运行配置。
	"port":        {},
	"socks-port":  {},
	"redir-port":  {},
	"tproxy-port": {},
	"mixed-port":  {},

	// 旧页面已隐藏的通用网络覆写项。
	"authentication":           {},
	"ipv6":                     {},
	"external-controller":      {},
	"external-controller-tls":  {},
	"external-controller-cors": {},
	"secret":                   {},
	"hosts":                    {},

	// 旧页面已隐藏的 DNS 覆写项。
	"dns": {},

	// 旧页面已隐藏的 Meta Features 覆写项（find-process-mode 已开放为客户端按需开关）。
	"geodata-mode":   {},
	"tcp-concurrent": {},
	"sniffer":        {},
	"geox-url":       {},

	// Tailscale 共存仅从内存 Session 读取，禁止写入 Persist override.json 或直接反序列化进 RawConfig。
	"cfa-tailscale": {},
}

func decodeFilteredOverride(content string, cfg *config.RawConfig) error {
	trimmed := strings.TrimSpace(content)
	if trimmed == "" || trimmed == "{}" {
		return nil
	}

	var payload map[string]any
	if err := json.Unmarshal([]byte(trimmed), &payload); err != nil {
		return err
	}

	for key := range legacyHiddenOverrideKeys {
		delete(payload, key)
	}
	lanPort, hasLanPort := consumeLanPortOverride(payload)

	filtered, err := json.Marshal(payload)
	if err != nil {
		return err
	}

	if err := json.NewDecoder(strings.NewReader(string(filtered))).Decode(cfg); err != nil {
		return err
	}
	if hasLanPort {
		cfg.MixedPort = lanPort
	}
	return nil
}

func patchOverride(cfg *config.RawConfig, _ string) error {
	if err := decodeFilteredOverride(ReadOverride(OverrideSlotPersist), cfg); err != nil {
		log.Warnln("Apply persist override: %s", err.Error())
	}
	filteredSession, _ := prepareSessionOverrideForDecode(ReadOverride(OverrideSlotSession))
	if err := decodeFilteredOverride(filteredSession, cfg); err != nil {
		log.Warnln("Apply session override: %s", err.Error())
	}
	return nil
}

const extendedUiModeOffline = "offline"

func isExtendedUiMode(mode string) bool {
	switch strings.ToLower(strings.TrimSpace(mode)) {
	case extendedUiModeOffline, "script":
		return true
	default:
		return false
	}
}

func prepareSessionOverrideForDecode(content string) (string, string) {
	trimmed := strings.TrimSpace(content)
	if trimmed == "" || trimmed == "{}" {
		return content, ""
	}

	var payload map[string]any
	if err := json.Unmarshal([]byte(trimmed), &payload); err != nil {
		return content, ""
	}

	extendedMode := ""
	if raw, ok := payload["mode"]; ok {
		if mode, ok := raw.(string); ok && isExtendedUiMode(mode) {
			extendedMode = strings.ToLower(strings.TrimSpace(mode))
			delete(payload, "mode")
		}
	}

	filtered, err := json.Marshal(payload)
	if err != nil {
		return content, extendedMode
	}
	return string(filtered), extendedMode
}

func resolveDirectTarget(cfg *config.RawConfig) string {
	targets := knownTemporaryRuleTargets(cfg)
	if _, ok := targets["Direct"]; ok {
		return "Direct"
	}
	return "DIRECT"
}

func resolveGlobalTarget(cfg *config.RawConfig) string {
	targets := knownTemporaryRuleTargets(cfg)
	if _, ok := targets["Auto"]; ok {
		return "Auto"
	}
	for _, g := range cfg.ProxyGroup {
		if name, ok := g["name"].(string); ok {
			name = strings.TrimSpace(name)
			if name != "" {
				return name
			}
		}
	}
	return "DIRECT"
}

func patchDirectGlobalFromSessionWithMeta(cfg *config.RawConfig, _ string, meta *ProcessedConfigMeta) error {
	_, extendedMode := prepareSessionOverrideForDecode(ReadOverride(OverrideSlotSession))
	return patchDirectGlobalModeWithMeta(cfg, extendedMode, meta)
}

func patchDirectGlobalMode(cfg *config.RawConfig, extendedMode string) error {
	return patchDirectGlobalModeWithMeta(cfg, extendedMode, nil)
}

// patchDirectGlobalModeWithMeta: when session mode is direct/global/offline, force mode=rule and override rules
// so that traffic uses MATCH,Direct / MATCH,Auto / MATCH,REJECT (falling back when Direct/Auto groups are absent).
// 直连模式下同时将 dns.nameserver 切换为 direct-nameserver（回退 default-nameserver），避免 respect-rules: true 时直连访问海外 DoH/DoT 断网。
func patchDirectGlobalModeWithMeta(cfg *config.RawConfig, extendedMode string, meta *ProcessedConfigMeta) error {
	if extendedMode == extendedUiModeOffline {
		if meta != nil {
			meta.NonProxyMode = true
		}
		cfg.Mode = T.Rule
		cfg.Rule = []string{"MATCH,REJECT"}
		cfg.DNS.NameServerPolicy = nil
		cfg.DNS.ProxyServerNameserverPolicy = nil
		log.Infoln("Applied offline mode overrides (all traffic REJECT)")
		return nil
	}

	switch cfg.Mode {
	case T.Direct:
		if meta != nil {
			meta.NonProxyMode = true
		}
		cfg.Mode = T.Rule
		cfg.Rule = []string{"MATCH," + resolveDirectTarget(cfg)}
		cfg.DNS.NameServerPolicy = nil
		cfg.DNS.ProxyServerNameserverPolicy = nil
		cfg.DNS.Fallback = nil
		if len(cfg.DNS.DirectNameServer) > 0 {
			cfg.DNS.NameServer = slices.Clone(cfg.DNS.DirectNameServer)
		} else if len(cfg.DNS.DefaultNameserver) > 0 {
			cfg.DNS.NameServer = slices.Clone(cfg.DNS.DefaultNameserver)
		}
		log.Infoln("Applied direct mode overrides (rules + direct DNS)")
	case T.Global:
		if meta != nil {
			meta.NonProxyMode = false
		}
		cfg.Mode = T.Rule
		cfg.Rule = []string{"MATCH," + resolveGlobalTarget(cfg)}
		cfg.DNS.NameServerPolicy = nil
		cfg.DNS.ProxyServerNameserverPolicy = nil
		log.Infoln("Applied global mode overrides (rules)")
	default:
		if meta != nil {
			meta.NonProxyMode = false
		}
		// rule or other: no override
	}
	return nil
}

// patchTemporaryRules prepends user-created rules only when the effective mode is Rule.
// Invalid entries are skipped so a bad persist rule cannot fail the whole config load.
func patchTemporaryRules(cfg *config.RawConfig, _ string) error {
	if cfg.Mode != T.Rule || len(cfg.ClashForAndroid.TemporaryRules) == 0 {
		return nil
	}

	targets := knownTemporaryRuleTargets(cfg)
	rules := make([]string, 0, len(cfg.ClashForAndroid.TemporaryRules)+len(cfg.Rule))
	skipped := 0
	for _, rule := range cfg.ClashForAndroid.TemporaryRules {
		ruleType := strings.TrimSpace(rule.RuleType)
		payload := strings.TrimSpace(rule.Payload)
		target := strings.TrimSpace(rule.Target)
		if !isAllowedTemporaryRule(ruleType, payload, target, targets) {
			skipped++
			log.Warnln("Skipped invalid temporary rule: type=%q payload=%q target=%q", ruleType, payload, target)
			continue
		}
		rules = append(rules, strings.Join([]string{ruleType, payload, target}, ","))
	}
	if skipped > 0 {
		log.Warnln("Skipped %d invalid temporary rules", skipped)
	}
	if len(rules) == 0 {
		return nil
	}
	cfg.Rule = append(rules, cfg.Rule...)
	log.Infoln("Applied %d temporary rules", len(rules))
	return nil
}

func isAllowedTemporaryRuleType(ruleType string) bool {
	switch strings.ToUpper(ruleType) {
	case "PROCESS-NAME", "DOMAIN-SUFFIX", "SRC-IP-CIDR":
		return true
	default:
		return false
	}
}

func hasReservedTemporaryRuleChars(s string) bool {
	return strings.ContainsAny(s, ",\n\r")
}

func knownTemporaryRuleTargets(cfg *config.RawConfig) map[string]struct{} {
	out := map[string]struct{}{
		"DIRECT":      {},
		"REJECT":      {},
		"REJECT-DROP": {},
		"PASS":        {},
	}
	for _, p := range cfg.Proxy {
		if name, ok := p["name"].(string); ok {
			name = strings.TrimSpace(name)
			if name != "" {
				out[name] = struct{}{}
			}
		}
	}
	for _, g := range cfg.ProxyGroup {
		if name, ok := g["name"].(string); ok {
			name = strings.TrimSpace(name)
			if name != "" {
				out[name] = struct{}{}
			}
		}
	}
	return out
}

func isAllowedTemporaryRule(ruleType, payload, target string, targets map[string]struct{}) bool {
	if ruleType == "" || payload == "" || target == "" {
		return false
	}
	if !isAllowedTemporaryRuleType(ruleType) {
		return false
	}
	if hasReservedTemporaryRuleChars(payload) || hasReservedTemporaryRuleChars(target) {
		return false
	}
	if _, ok := targets[target]; !ok {
		return false
	}
	return true
}

func patchProxyAdsBlock(cfg *config.RawConfig, profileDir string) error {
	return patchProxyAdsBlockWithMeta(cfg, profileDir, nil)
}

func patchProxyAdsBlockWithMeta(cfg *config.RawConfig, profileDir string, meta *ProcessedConfigMeta) error {
	enableProxyAdsBlock := true

	var persist overrideProxyAdsBlock
	if err := json.Unmarshal([]byte(ReadOverride(OverrideSlotPersist)), &persist); err == nil && persist.ProxyAdsBlock != nil {
		enableProxyAdsBlock = *persist.ProxyAdsBlock
	}

	var session overrideProxyAdsBlock
	if err := json.Unmarshal([]byte(ReadOverride(OverrideSlotSession)), &session); err == nil && session.ProxyAdsBlock != nil {
		enableProxyAdsBlock = *session.ProxyAdsBlock
	}

	// 不再注入 rule-set:ads 的 nameserver-policy；订阅或历史配置若含此项则一律剔除。
	stripAdsNameserverPolicyFromDNS(cfg)

	_, hasAdsProvider := cfg.RuleProvider["ads"]
	savedIdx := getSavedProxyAdsRuleIdx(profileDir)

	if enableProxyAdsBlock {
		if !hasAdsProvider {
			if meta != nil {
				meta.HasProxyAdsRuleIdxUpdate = true
				meta.ProxyAdsRuleIdx = nil
			}
			savedIdx = nil
		}

		rulePresent := false
		for _, rule := range cfg.Rule {
			if strings.TrimSpace(rule) == proxyAdsBlockRule {
				rulePresent = true
				break
			}
		}
		if rulePresent && meta != nil {
			meta.HasProxyAdsRuleIdxUpdate = true
			meta.ProxyAdsRuleIdx = nil
		}

		if hasAdsProvider && !rulePresent {
			insertAt := defaultProxyAdsRuleInsertIndex(cfg.Rule)
			if savedIdx != nil {
				insertAt = *savedIdx
				if insertAt < 0 {
					insertAt = 0
				}
				if insertAt > len(cfg.Rule) {
					insertAt = len(cfg.Rule)
				}
				if meta != nil {
					meta.HasProxyAdsRuleIdxUpdate = true
					meta.ProxyAdsRuleIdx = nil
				}
			}
			cfg.Rule = insertStringAt(cfg.Rule, insertAt, proxyAdsBlockRule)
			log.Infoln("代理广告拦截：已按索引 %d 插入广告规则", insertAt)
		}
		return nil
	}

	for i, rule := range cfg.Rule {
		if strings.TrimSpace(rule) == proxyAdsBlockRule {
			if meta != nil {
				idx := i
				meta.HasProxyAdsRuleIdxUpdate = true
				meta.ProxyAdsRuleIdx = &idx
			}
			break
		}
	}
	nextRules := make([]string, 0, len(cfg.Rule))
	for _, rule := range cfg.Rule {
		if strings.TrimSpace(rule) == proxyAdsBlockRule {
			continue
		}
		nextRules = append(nextRules, rule)
	}
	cfg.Rule = nextRules

	log.Infoln("代理广告拦截：已移除广告规则")
	return nil
}

func defaultProxyAdsRuleInsertIndex(rules []string) int {
	for i, rule := range rules {
		t := strings.TrimSpace(rule)
		if strings.HasPrefix(t, "RULE-SET,c-wl-dir,") {
			return intMin(i+1, len(rules))
		}
	}
	for i, rule := range rules {
		t := strings.TrimSpace(rule)
		if strings.HasPrefix(t, "RULE-SET,google,") || strings.Contains(t, "(RULE-SET,google)") || strings.Contains(t, "(RULE-SET,google,") {
			return i
		}
	}
	for i, rule := range rules {
		t := strings.TrimSpace(rule)
		if strings.HasPrefix(t, "RULE-SET,privateip,") {
			return intMin(i+1, len(rules))
		}
	}
	for i, rule := range rules {
		t := strings.TrimSpace(rule)
		if strings.HasPrefix(t, "MATCH,") {
			return i
		}
	}
	return len(rules)
}

func insertStringAt(slice []string, index int, item string) []string {
	if index < 0 {
		index = 0
	}
	if index > len(slice) {
		index = len(slice)
	}
	out := make([]string, 0, len(slice)+1)
	out = append(out, slice[:index]...)
	out = append(out, item)
	out = append(out, slice[index:]...)
	return out
}

// nameServerPolicyAdsKeyResolve 解析与 canonical 等价的实际键名（精确匹配或 Trim 后相等），兼容 YAML/覆写合并产生的键名差异。
func nameServerPolicyAdsKeyResolve(m *orderedmap.OrderedMap[string, any], canonical string) (string, bool) {
	if m == nil {
		return "", false
	}
	if _, ok := m.Get(canonical); ok {
		return canonical, true
	}
	for p := m.Oldest(); p != nil; p = p.Next() {
		if strings.TrimSpace(p.Key) == canonical {
			return p.Key, true
		}
	}
	return "", false
}

func stripAdsNameserverPolicyFromDNS(cfg *config.RawConfig) {
	stripAdsNameserverPolicyEntry(&cfg.DNS.NameServerPolicy)
	stripAdsNameserverPolicyEntry(&cfg.DNS.ProxyServerNameserverPolicy)
}

// stripAdsNameserverPolicyEntry 从 nameserver-policy（或 proxy-server-nameserver-policy）移除 rule-set:ads。
func stripAdsNameserverPolicyEntry(m **orderedmap.OrderedMap[string, any]) {
	om := *m
	if om == nil {
		return
	}
	k, ok := nameServerPolicyAdsKeyResolve(om, proxyAdsNsPolicyKey)
	if !ok {
		return
	}
	if _, deleted := om.Delete(k); deleted && om.Len() == 0 {
		*m = nil
	}
}

func intMin(a, b int) int {
	if a < b {
		return a
	}
	return b
}

type overrideProxyDelayTest struct {
	ProxyDelayTestTimeoutMs   *int `json:"proxy-delay-test-timeout-ms"`
	ProxyDelayTestConcurrency *int `json:"proxy-delay-test-concurrency"`
}

func patchProxyGroupTimeoutWithMeta(cfg *config.RawConfig, _ string, meta *ProcessedConfigMeta) error {
	var session overrideProxyDelayTest
	if err := json.Unmarshal([]byte(ReadOverride(OverrideSlotSession)), &session); err != nil {
		if meta != nil {
			meta.HealthCheckWorkerLimit = 30
		}
		return nil
	}
	if session.ProxyDelayTestTimeoutMs != nil && *session.ProxyDelayTestTimeoutMs > 0 {
		timeout := *session.ProxyDelayTestTimeoutMs
		for _, group := range cfg.ProxyGroup {
			group["timeout"] = timeout
		}
		log.Infoln("Applied proxy-delay-test-timeout override: %dms", timeout)
	}
	limit := 30
	if session.ProxyDelayTestConcurrency != nil && *session.ProxyDelayTestConcurrency > 0 {
		limit = *session.ProxyDelayTestConcurrency
	}
	if meta != nil {
		meta.HealthCheckWorkerLimit = limit
	}
	return nil
}

func patchExternalController(cfg *config.RawConfig, _ string) error {
	cfg.ExternalController = ""
	cfg.ExternalControllerTLS = ""

	return nil
}

func patchGeneral(cfg *config.RawConfig, profileDir string) error {
	cfg.Interface = ""
	cfg.RoutingMark = 0
	if cfg.ExternalController != "" || cfg.ExternalControllerTLS != "" {
		cfg.ExternalUI = profileDir + "/ui"
	}

	return nil
}

func patchProfile(cfg *config.RawConfig, _ string) error {
	cfg.Profile.StoreSelected = false
	cfg.Profile.StoreFakeIP = true

	return nil
}

func patchDns(cfg *config.RawConfig, _ string) error {
	if !cfg.DNS.Enable {
		cfg.DNS = config.DefaultRawConfig().DNS
		cfg.DNS.Enable = true
		cfg.DNS.NameServer = slices.Clone(defaultNameServers)
		cfg.DNS.EnhancedMode = C.DNSFakeIP
		cfg.DNS.FakeIPRange = defaultFakeIPRange
		cfg.DNS.FakeIPFilter = slices.Clone(defaultFakeIPFilter)

		cfg.ClashForAndroid.AppendSystemDNS = true
	}

	if cfg.ClashForAndroid.AppendSystemDNS {
		cfg.DNS.NameServer = append(slices.Clone(cfg.DNS.NameServer), "system://")
	}

	return nil
}

func patchTun(cfg *config.RawConfig, _ string) error {
	cfg.Tun.Enable = false
	cfg.Tun.AutoRoute = false
	cfg.Tun.AutoDetectInterface = false
	return nil
}

func patchListeners(cfg *config.RawConfig, _ string) error {
	newListeners := make([]map[string]any, 0, len(cfg.Listeners))
	for _, mapping := range cfg.Listeners {
		if proxyType, existType := mapping["type"].(string); existType {
			switch proxyType {
			case "tproxy", "redir", "tun":
				continue // remove those listeners which is not supported
			}
		}
		newListeners = append(newListeners, mapping)
	}
	cfg.Listeners = newListeners
	return nil
}

func patchProviders(cfg *config.RawConfig, profileDir string) error {
	forEachProviders(cfg, func(index int, total int, key string, provider map[string]any, prefix string) {
		path, _ := provider["path"].(string)
		if len(path) > 0 {
			path = common.ResolveAsRoot(path)
		} else if url, ok := provider["url"].(string); ok {
			path = prefix + "/" + utils.MakeHash([]byte(url)).String() // same as C.GetPathByHash
		} else {
			return // both path and url are empty, maybe inline provider
		}
		provider["path"] = profileDir + "/providers/" + path
	})

	return nil
}

func validConfig(cfg *config.RawConfig, _ string) error {
	if len(cfg.Proxy) == 0 && len(cfg.ProxyProvider) == 0 {
		return errors.New("profile does not contain `proxies` or `proxy-providers`")
	}

	if _, err := regexp2.Compile(cfg.ClashForAndroid.UiSubtitlePattern, regexp2.IgnoreCase|regexp2.Compiled); err != nil {
		return fmt.Errorf("compile ui-subtitle-pattern: %s", err.Error())
	}

	return nil
}

func process(cfg *config.RawConfig, profileDir string) (ProcessedConfigMeta, error) {
	processMu.Lock()
	defer processMu.Unlock()

	meta := ProcessedConfigMeta{
		ProfileDir:             profileDir,
		HealthCheckWorkerLimit: 30,
	}
	for _, p := range processors {
		if err := p(cfg, profileDir, &meta); err != nil {
			return ProcessedConfigMeta{}, err
		}
	}

	return meta, nil
}

func applyProcessedConfigMeta(meta ProcessedConfigMeta) {
	tunnel.SetNonProxyMode(meta.NonProxyMode)
	limit := meta.HealthCheckWorkerLimit
	if limit <= 0 {
		limit = 30
	}
	provider.SetHealthCheckWorkerLimit(limit)
	log.Infoln("Applied proxy-delay-test-concurrency: %d", provider.EffectiveHealthCheckWorkerLimit())
	if meta.HasProxyAdsRuleIdxUpdate {
		setSavedProxyAdsRuleIdx(meta.ProfileDir, meta.ProxyAdsRuleIdx)
	}
}
