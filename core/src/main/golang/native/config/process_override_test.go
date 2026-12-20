package config

import (
	"testing"

	"github.com/metacubex/mihomo/common/orderedmap"
	"github.com/metacubex/mihomo/config"
	T "github.com/metacubex/mihomo/tunnel"
)

func TestDecodeFilteredOverrideAppliesLanPort(t *testing.T) {
	cfg := &config.RawConfig{MixedPort: 7890}
	if err := decodeFilteredOverride(`{"cfa-lan-port":41234}`, cfg); err != nil {
		t.Fatal(err)
	}
	if cfg.MixedPort != 41234 {
		t.Fatalf("mixed port = %d, want 41234", cfg.MixedPort)
	}
}

func TestDecodeFilteredOverrideKeepsLegacyMixedPortStripped(t *testing.T) {
	cfg := &config.RawConfig{MixedPort: 7890}
	if err := decodeFilteredOverride(`{"mixed-port":41234}`, cfg); err != nil {
		t.Fatal(err)
	}
	if cfg.MixedPort != 7890 {
		t.Fatalf("legacy mixed-port override applied: %d", cfg.MixedPort)
	}
}

func TestDecodeFilteredOverrideIgnoresInvalidLanPort(t *testing.T) {
	cfg := &config.RawConfig{MixedPort: 7890}
	if err := decodeFilteredOverride(`{"cfa-lan-port":0}`, cfg); err != nil {
		t.Fatal(err)
	}
	if cfg.MixedPort != 7890 {
		t.Fatalf("invalid lan port applied: %d", cfg.MixedPort)
	}
}

func TestDecodeFilteredOverrideKeepsUnifiedDelay(t *testing.T) {
	cfg := &config.RawConfig{}
	if err := decodeFilteredOverride(`{"unified-delay":true}`, cfg); err != nil {
		t.Fatal(err)
	}
	if !cfg.UnifiedDelay {
		t.Fatal("unified-delay in persist/session override must not be stripped")
	}
}

func newModeOverrideTestConfig(mode T.TunnelMode) *config.RawConfig {
	nsPolicy := orderedmap.New[string, any]()
	nsPolicy.Set("rule-set:google", "https://1.1.1.1/dns-query")
	proxyNsPolicy := orderedmap.New[string, any]()
	proxyNsPolicy.Set("rule-set:cn", "https://dns.alidns.com/dns-query")

	return &config.RawConfig{
		Mode: mode,
		ProxyGroup: []map[string]any{
			{"name": "Auto", "type": "fallback"},
			{"name": "Direct", "type": "select"},
		},
		RuleProvider: map[string]map[string]any{
			"ads": {"type": "http"},
		},
		Rule: []string{
			"DOMAIN,example.com,Auto",
			"MATCH,Auto",
		},
		DNS: config.RawDNS{
			NameServerPolicy:            nsPolicy,
			ProxyServerNameserverPolicy: proxyNsPolicy,
		},
	}
}

func TestModeOverridesClearBothPoliciesAndAdsRule(t *testing.T) {
	cases := []struct {
		name         string
		mode         T.TunnelMode
		extendedMode string
		wantRule     string
	}{
		{name: "direct", mode: T.Direct, wantRule: "MATCH,Direct"},
		{name: "global", mode: T.Global, wantRule: "MATCH,Auto"},
		{name: "offline", mode: T.Rule, extendedMode: extendedUiModeOffline, wantRule: "MATCH,REJECT"},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cfg := newModeOverrideTestConfig(tc.mode)
			if err := patchProxyAdsBlock(cfg, ""); err != nil {
				t.Fatal(err)
			}
			if err := patchDirectGlobalMode(cfg, tc.extendedMode); err != nil {
				t.Fatal(err)
			}
			if cfg.Mode != T.Rule {
				t.Fatalf("mode = %v, want rule", cfg.Mode)
			}
			if len(cfg.Rule) != 1 || cfg.Rule[0] != tc.wantRule {
				t.Fatalf("rules = %v, want [%s]", cfg.Rule, tc.wantRule)
			}
			if cfg.DNS.NameServerPolicy != nil {
				t.Fatal("dns.nameserver-policy must be nil")
			}
			if cfg.DNS.ProxyServerNameserverPolicy != nil {
				t.Fatal("dns.proxy-server-nameserver-policy must be nil")
			}
		})
	}
}

func TestDirectModeSwitchesNameserverToDirectAndGlobalKeepsOriginal(t *testing.T) {
	directCfg := newModeOverrideTestConfig(T.Direct)
	directCfg.DNS.NameServer = []string{"https://1.1.1.1/dns-query"}
	directCfg.DNS.DirectNameServer = []string{"https://223.5.5.5/dns-query"}
	directCfg.DNS.Fallback = []string{"https://8.8.8.8/dns-query"}
	if err := patchDirectGlobalMode(directCfg, ""); err != nil {
		t.Fatal(err)
	}
	if len(directCfg.DNS.NameServer) != 1 || directCfg.DNS.NameServer[0] != "https://223.5.5.5/dns-query" {
		t.Fatalf("direct mode nameserver = %v, want [https://223.5.5.5/dns-query]", directCfg.DNS.NameServer)
	}
	if directCfg.DNS.Fallback != nil {
		t.Fatalf("direct mode fallback = %v, want nil", directCfg.DNS.Fallback)
	}

	fallbackCfg := newModeOverrideTestConfig(T.Direct)
	fallbackCfg.DNS.NameServer = []string{"https://1.1.1.1/dns-query"}
	fallbackCfg.DNS.DefaultNameserver = []string{"tls://223.5.5.5:853"}
	if err := patchDirectGlobalMode(fallbackCfg, ""); err != nil {
		t.Fatal(err)
	}
	if len(fallbackCfg.DNS.NameServer) != 1 || fallbackCfg.DNS.NameServer[0] != "tls://223.5.5.5:853" {
		t.Fatalf("direct fallback nameserver = %v, want [tls://223.5.5.5:853]", fallbackCfg.DNS.NameServer)
	}

	globalCfg := newModeOverrideTestConfig(T.Global)
	globalCfg.DNS.NameServer = []string{"https://1.1.1.1/dns-query"}
	globalCfg.DNS.DirectNameServer = []string{"https://223.5.5.5/dns-query"}
	globalCfg.DNS.Fallback = []string{"https://8.8.8.8/dns-query"}
	if err := patchDirectGlobalMode(globalCfg, ""); err != nil {
		t.Fatal(err)
	}
	if len(globalCfg.DNS.NameServer) != 1 || globalCfg.DNS.NameServer[0] != "https://1.1.1.1/dns-query" {
		t.Fatalf("global mode nameserver = %v, want [https://1.1.1.1/dns-query]", globalCfg.DNS.NameServer)
	}
	if len(globalCfg.DNS.Fallback) != 1 || globalCfg.DNS.Fallback[0] != "https://8.8.8.8/dns-query" {
		t.Fatalf("global mode fallback = %v, want [https://8.8.8.8/dns-query]", globalCfg.DNS.Fallback)
	}
}

func TestDefaultProxyAdsRuleInsertIndexBeforeGoogle(t *testing.T) {
	afterWl := []string{
		"RULE-SET,privateip,Direct,no-resolve",
		"RULE-SET,c-wl-dir,Direct",
		"RULE-SET,google,Google",
		"RULE-SET,trackerslist,Direct",
		"MATCH,Final",
	}
	if got := defaultProxyAdsRuleInsertIndex(afterWl); got != 2 {
		t.Fatalf("after c-wl-dir index = %d, want 2", got)
	}

	beforeGoogle := []string{
		"AND,((NETWORK,UDP),(DST-PORT,443),(RULE-SET,google)),REJECT",
		"RULE-SET,google,Google",
		"RULE-SET,trackerslist,Direct",
		"MATCH,Final",
	}
	if got := defaultProxyAdsRuleInsertIndex(beforeGoogle); got != 0 {
		t.Fatalf("before google index = %d, want 0", got)
	}

	afterPrivateIP := []string{
		"RULE-SET,privateip,Direct,no-resolve",
		"RULE-SET,cn,Direct",
		"MATCH,Final",
	}
	if got := defaultProxyAdsRuleInsertIndex(afterPrivateIP); got != 1 {
		t.Fatalf("after privateip index = %d, want 1", got)
	}
}
