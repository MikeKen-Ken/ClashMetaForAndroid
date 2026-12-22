package config

import (
	"slices"
	"strings"
	"testing"

	mihomoConfig "github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	T "github.com/metacubex/mihomo/tunnel"
)

func newTailscaleTestConfig() *mihomoConfig.RawConfig {
	return &mihomoConfig.RawConfig{
		Mode: T.Rule,
		DNS: mihomoConfig.RawDNS{
			Enable:           true,
			FakeIPFilterMode: C.FilterRule,
			FakeIPFilter: []string{
				"RULE-SET,private,real-ip",
				"MATCH,fake-ip",
			},
		},
		Proxy: []map[string]any{
			{
				"name": "HK-1",
				"type": "ss",
			},
		},
		ProxyGroup: []map[string]any{
			{
				"name":    "Auto",
				"type":    "url-test",
				"proxies": []any{"HK-1"},
			},
			{
				"name":    "Google",
				"type":    "select",
				"proxies": []any{"HK-1"},
			},
		},
		Rule: []string{
			"PROCESS-NAME,tailscale.exe,DIRECT",
			"PROCESS-NAME,tailscaled.exe,DIRECT",
			"PROCESS-NAME,tailscale-ipn.exe,DIRECT",
			"IP-CIDR,100.64.0.0/10,DIRECT,no-resolve",
			"IP-CIDR6,fd7a:115c:a1e0::/48,Direct,no-resolve",
			"DOMAIN-SUFFIX,google.com,Google",
			"MATCH,Auto",
		},
	}
}

func TestTailscaleOverrideDisabledLeavesConfigUntouched(t *testing.T) {
	ClearOverride(OverrideSlotSession)
	t.Cleanup(func() { ClearOverride(OverrideSlotSession) })

	cfg := newTailscaleTestConfig()
	if err := patchTailscaleOverride(cfg, ""); err != nil {
		t.Fatal(err)
	}
	if len(cfg.Proxy) != 1 {
		t.Fatalf("expected 1 proxy when disabled, got %d", len(cfg.Proxy))
	}
	if cfg.Rule[0] != "PROCESS-NAME,tailscale.exe,DIRECT" {
		t.Fatalf("expected rules untouched when disabled, got %q", cfg.Rule[0])
	}
}

func TestTailscaleOverrideInjectsProxyRulesAndFakeIP(t *testing.T) {
	ClearOverride(OverrideSlotSession)
	t.Cleanup(func() { ClearOverride(OverrideSlotSession) })

	WriteOverride(OverrideSlotSession, `{"cfa-tailscale":{"enabled":true,"hostname":"pixel-clash","auth-key":"TEST_ONLY_PLACEHOLDER_KEY"}}`)

	cfg := newTailscaleTestConfig()
	cfg.Proxy = append(cfg.Proxy, map[string]any{
		"name":         "TAILSCALE",
		"type":         "tailscale",
		"dialer-proxy": "Auto",
	})

	if err := patchTailscaleOverride(cfg, ""); err != nil {
		t.Fatal(err)
	}

	var tsProxy map[string]any
	for _, p := range cfg.Proxy {
		if p["name"] == "TAILSCALE" {
			tsProxy = p
		}
	}
	if tsProxy == nil {
		t.Fatal("expected TAILSCALE proxy to be injected")
	}
	if tsProxy["type"] != "tailscale" {
		t.Fatalf("type = %v, want tailscale", tsProxy["type"])
	}
	if tsProxy["hostname"] != "pixel-clash" {
		t.Fatalf("hostname = %v, want pixel-clash", tsProxy["hostname"])
	}
	if tsProxy["state-dir"] != "tailscale" {
		t.Fatalf("state-dir = %v, want relative 'tailscale'", tsProxy["state-dir"])
	}
	if tsProxy["auth-key"] != "TEST_ONLY_PLACEHOLDER_KEY" {
		t.Fatalf("auth-key mismatch: %v", tsProxy["auth-key"])
	}
	if _, hasDialer := tsProxy["dialer-proxy"]; hasDialer {
		t.Fatal("TAILSCALE proxy must never have dialer-proxy")
	}

	// Never leak TAILSCALE into proxy groups
	for _, g := range cfg.ProxyGroup {
		if proxies, ok := g["proxies"].([]any); ok {
			for _, name := range proxies {
				if name == "TAILSCALE" {
					t.Fatalf("TAILSCALE leaked into proxy-group %v", g["name"])
				}
			}
		}
	}

	// Rules: Tailscale CIDRs prepended, desktop-official rules removed
	if len(cfg.Rule) < 2 || cfg.Rule[0] != tailscaleRuleV4 || cfg.Rule[1] != tailscaleRuleV6 {
		t.Fatalf("unexpected head rules: %v", cfg.Rule)
	}
	for _, r := range cfg.Rule {
		lower := strings.ToLower(r)
		if strings.Contains(lower, "tailscaled.exe") || strings.Contains(lower, "tailscale.exe") || strings.Contains(lower, "tailscale-ipn.exe") {
			t.Fatalf("desktop process rule should be stripped: %s", r)
		}
		if strings.HasPrefix(lower, "ip-cidr,100.64.0.0/10,") && r != tailscaleRuleV4 {
			t.Fatalf("conflicting 100.64.0.0/10 rule survived: %s", r)
		}
	}

	// Fake-IP filter entries inserted before MATCH,fake-ip
	matchIdx := slices.Index(cfg.DNS.FakeIPFilter, "MATCH,fake-ip")
	tsIdx := slices.Index(cfg.DNS.FakeIPFilter, "DOMAIN-SUFFIX,ts.net,real-ip")
	if tsIdx < 0 || matchIdx < 0 || tsIdx > matchIdx {
		t.Fatalf("expected ts.net real-ip before MATCH,fake-ip, got %v", cfg.DNS.FakeIPFilter)
	}
}

func TestTailscaleOverrideOmitsEmptyAuthKeyAndDefaultsHostname(t *testing.T) {
	ClearOverride(OverrideSlotSession)
	t.Cleanup(func() { ClearOverride(OverrideSlotSession) })

	WriteOverride(OverrideSlotSession, `{"cfa-tailscale":{"enabled":true,"hostname":"  ","auth-key":"  "}}`)

	cfg := newTailscaleTestConfig()
	if err := patchTailscaleOverride(cfg, ""); err != nil {
		t.Fatal(err)
	}
	tsProxy := cfg.Proxy[len(cfg.Proxy)-1]
	if tsProxy["hostname"] != "mihomo-client" {
		t.Fatalf("hostname = %v, want mihomo-client", tsProxy["hostname"])
	}
	if _, hasAuth := tsProxy["auth-key"]; hasAuth {
		t.Fatal("empty auth-key must be omitted from proxy map")
	}
}

func TestSanitizeRawConfigForExportStripsTailscaleAuthKeyAndInjectedEntries(t *testing.T) {
	ClearOverride(OverrideSlotSession)
	t.Cleanup(func() { ClearOverride(OverrideSlotSession) })

	WriteOverride(OverrideSlotSession, `{"cfa-tailscale":{"enabled":true,"hostname":"phone","auth-key":"TEST_SECRET_DO_NOT_EXPORT"}}`)

	cfg := newTailscaleTestConfig()
	cfg.Proxy = append(cfg.Proxy, map[string]any{
		"name":     "CustomTS",
		"type":     "tailscale",
		"auth-key": "OTHER_SECRET_DO_NOT_EXPORT",
	})
	if err := patchTailscaleOverride(cfg, ""); err != nil {
		t.Fatal(err)
	}

	SanitizeRawConfigForExport(cfg, "")

	for _, p := range cfg.Proxy {
		if p["name"] == "TAILSCALE" {
			t.Fatal("injected TAILSCALE proxy must be removed on export")
		}
		if _, hasAuth := p["auth-key"]; hasAuth {
			t.Fatalf("auth-key leaked on export for proxy %v", p["name"])
		}
	}
	for _, r := range cfg.Rule {
		if r == tailscaleRuleV4 || r == tailscaleRuleV6 {
			t.Fatalf("injected tailscale rule leaked on export: %s", r)
		}
	}
}

func TestPersistOverrideCannotInjectTailscale(t *testing.T) {
	cfg := newTailscaleTestConfig()
	if err := decodeFilteredOverride(`{"cfa-tailscale":{"enabled":true,"auth-key":"SHOULD_BE_STRIPPED"}}`, cfg); err != nil {
		t.Fatal(err)
	}
	if len(cfg.Proxy) != 1 {
		t.Fatalf("persist override must never inject TAILSCALE, got %d proxies", len(cfg.Proxy))
	}
}
