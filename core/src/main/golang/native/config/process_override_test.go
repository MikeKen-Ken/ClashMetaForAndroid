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
