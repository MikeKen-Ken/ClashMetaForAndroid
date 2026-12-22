package config

import (
	"encoding/json"
	"strings"

	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	T "github.com/metacubex/mihomo/tunnel"
)

const (
	tailscaleProxyName   = "TAILSCALE"
	tailscaleDefaultHost = "mihomo-client"
	tailscaleRuleV4      = "IP-CIDR,100.64.0.0/10,TAILSCALE,no-resolve"
	tailscaleRuleV6      = "IP-CIDR6,fd7a:115c:a1e0::/48,TAILSCALE,no-resolve"
)

type sessionTailscalePayload struct {
	Tailscale *sessionTailscaleConfig `json:"cfa-tailscale"`
}

type sessionTailscaleConfig struct {
	Enabled  *bool  `json:"enabled"`
	Hostname string `json:"hostname"`
	AuthKey  string `json:"auth-key"`
}

func readSessionTailscaleConfig() *sessionTailscaleConfig {
	raw := strings.TrimSpace(ReadOverride(OverrideSlotSession))
	if raw == "" || raw == "{}" {
		return nil
	}
	var payload sessionTailscalePayload
	if err := json.Unmarshal([]byte(raw), &payload); err != nil {
		return nil
	}
	return payload.Tailscale
}

func isSessionTailscaleOverrideEnabled() bool {
	ts := readSessionTailscaleConfig()
	return ts != nil && ts.Enabled != nil && *ts.Enabled
}

func isTailscaleProxyEntry(proxy map[string]any) bool {
	if proxy == nil {
		return false
	}
	t, _ := proxy["type"].(string)
	return strings.EqualFold(strings.TrimSpace(t), "tailscale")
}

func isConflictingDesktopOrTailnetRule(rule string) bool {
	lower := strings.ToLower(strings.TrimSpace(rule))
	return strings.HasPrefix(lower, "ip-cidr,100.64.0.0/10,") ||
		strings.HasPrefix(lower, "ip-cidr6,fd7a:115c:a1e0::/48,") ||
		strings.HasPrefix(lower, "process-name,tailscale.exe,") ||
		strings.HasPrefix(lower, "process-name,tailscaled.exe,") ||
		strings.HasPrefix(lower, "process-name,tailscale-ipn.exe,")
}

func isInjectedTailscaleRule(rule string) bool {
	trimmed := strings.TrimSpace(rule)
	return strings.EqualFold(trimmed, tailscaleRuleV4) ||
		strings.EqualFold(trimmed, tailscaleRuleV6)
}

func ensureTailscaleFakeIPFilter(cfg *config.RawConfig) {
	if cfg == nil || !cfg.DNS.Enable {
		return
	}
	domains := []string{"ts.net", "tailscale.com", "tailscale.io"}
	if cfg.DNS.FakeIPFilterMode == C.FilterRule {
		existing := make(map[string]struct{}, len(cfg.DNS.FakeIPFilter))
		matchIdx := -1
		for i, entry := range cfg.DNS.FakeIPFilter {
			lower := strings.ToLower(strings.TrimSpace(entry))
			existing[lower] = struct{}{}
			if matchIdx == -1 && strings.HasPrefix(lower, "match,") {
				matchIdx = i
			}
		}
		toAdd := make([]string, 0, len(domains))
		for _, d := range domains {
			rule := "DOMAIN-SUFFIX," + d + ",real-ip"
			if _, ok := existing[strings.ToLower(rule)]; !ok {
				toAdd = append(toAdd, rule)
			}
		}
		if len(toAdd) == 0 {
			return
		}
		if matchIdx >= 0 {
			out := make([]string, 0, len(cfg.DNS.FakeIPFilter)+len(toAdd))
			out = append(out, cfg.DNS.FakeIPFilter[:matchIdx]...)
			out = append(out, toAdd...)
			out = append(out, cfg.DNS.FakeIPFilter[matchIdx:]...)
			cfg.DNS.FakeIPFilter = out
		} else {
			cfg.DNS.FakeIPFilter = append(cfg.DNS.FakeIPFilter, toAdd...)
		}
		return
	}

	existing := make(map[string]struct{}, len(cfg.DNS.FakeIPFilter))
	for _, entry := range cfg.DNS.FakeIPFilter {
		existing[strings.ToLower(strings.TrimSpace(entry))] = struct{}{}
	}
	for _, d := range domains {
		pattern := "+." + d
		if _, ok := existing[pattern]; !ok {
			cfg.DNS.FakeIPFilter = append(cfg.DNS.FakeIPFilter, pattern)
			existing[pattern] = struct{}{}
		}
	}
}

// patchTailscaleOverride injects Android's local built-in type: tailscale outbound
// strictly from OverrideSlotSession (never OverrideSlotPersist or WebDAV YAML),
// so WebDAV runtime YAML sync from Windows Desktop (desktop-official) never wipes it.
func patchTailscaleOverride(cfg *config.RawConfig, _ string) error {
	ts := readSessionTailscaleConfig()
	if ts == nil || ts.Enabled == nil || !*ts.Enabled {
		return nil
	}

	hostname := strings.TrimSpace(ts.Hostname)
	if hostname == "" {
		hostname = tailscaleDefaultHost
	}

	proxy := map[string]any{
		"name":          tailscaleProxyName,
		"type":          "tailscale",
		"hostname":      hostname,
		"state-dir":     "tailscale",
		"ephemeral":     false,
		"udp":           true,
		"accept-routes": true,
	}
	if authKey := strings.TrimSpace(ts.AuthKey); authKey != "" {
		proxy["auth-key"] = authKey
	}

	replaced := false
	nextProxies := make([]map[string]any, 0, len(cfg.Proxy)+1)
	for _, p := range cfg.Proxy {
		if p == nil {
			continue
		}
		if isTailscaleProxyEntry(p) {
			delete(p, "dialer-proxy")
		}
		name, _ := p["name"].(string)
		if strings.EqualFold(strings.TrimSpace(name), tailscaleProxyName) {
			if !replaced {
				nextProxies = append(nextProxies, proxy)
				replaced = true
			}
			continue
		}
		nextProxies = append(nextProxies, p)
	}
	if !replaced {
		nextProxies = append(nextProxies, proxy)
	}
	cfg.Proxy = nextProxies

	if cfg.Mode == T.Rule {
		nextRules := make([]string, 0, len(cfg.Rule)+2)
		nextRules = append(nextRules, tailscaleRuleV4, tailscaleRuleV6)
		for _, r := range cfg.Rule {
			if isConflictingDesktopOrTailnetRule(r) {
				continue
			}
			nextRules = append(nextRules, r)
		}
		cfg.Rule = nextRules
	}

	ensureTailscaleFakeIPFilter(cfg)
	log.Infoln("Applied local Tailscale session override (hostname=%s, hasAuthKey=%v)", hostname, strings.TrimSpace(ts.AuthKey) != "")
	return nil
}

// sanitizeTailscaleForExport strips auth-key from every type: tailscale proxy unconditionally,
// and removes Android-injected TAILSCALE proxy/rules when the session override is active.
func sanitizeTailscaleForExport(cfg *config.RawConfig) {
	if cfg == nil {
		return
	}
	stripInjected := isSessionTailscaleOverrideEnabled()

	if len(cfg.Proxy) > 0 {
		out := make([]map[string]any, 0, len(cfg.Proxy))
		for _, p := range cfg.Proxy {
			if p == nil {
				continue
			}
			if isTailscaleProxyEntry(p) {
				delete(p, "auth-key")
				name, _ := p["name"].(string)
				if stripInjected && strings.EqualFold(strings.TrimSpace(name), tailscaleProxyName) {
					continue
				}
			}
			out = append(out, p)
		}
		cfg.Proxy = out
	}

	if stripInjected && len(cfg.Rule) > 0 {
		out := make([]string, 0, len(cfg.Rule))
		for _, r := range cfg.Rule {
			if isInjectedTailscaleRule(r) {
				continue
			}
			out = append(out, r)
		}
		cfg.Rule = out
	}
}
