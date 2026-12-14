package config

import (
	"path/filepath"
	"strings"
	"testing"

	mihomoConfig "github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"gopkg.in/yaml.v3"
)

func TestSanitizeRawConfigForExportStandalonePassesNonCmfaSafePath(t *testing.T) {
	profileDir := "/data/user/0/com.example.clash/files/imported/test-uuid"
	rawYAML := `
mixed-port: 7890
mode: rule
dns:
  enable: true
  nameserver:
    - 223.5.5.5
    - system://
clash-for-android:
  append-system-dns: true
proxies:
  - name: "NodeA"
    type: ss
    server: 1.2.3.4
    port: 8388
    cipher: aes-128-gcm
    password: secret
proxy-groups:
  - name: "Proxy"
    type: select
    proxies:
      - NodeA
proxy-providers:
  sub1:
    type: http
    url: "https://example.com/sub1.yaml"
    path: "/data/user/0/com.example.clash/files/imported/test-uuid/providers/proxies/sub1.yaml"
    interval: 3600
rule-providers:
  ads:
    type: http
    behavior: domain
    url: "https://example.com/ads.yaml"
    path: "/data/user/0/com.example.clash/files/imported/test-uuid/providers/rules/ads.yaml"
    interval: 86400
  ext:
    type: http
    behavior: classical
    url: "https://example.com/ext.yaml"
    path: "/sdcard/Download/ext.yaml"
    interval: 86400
rules:
  - RULE-SET,ads,REJECT
  - MATCH,Proxy
`
	rawCfg, err := mihomoConfig.UnmarshalRawConfig([]byte(rawYAML))
	if err != nil {
		t.Fatalf("unmarshal input: %v", err)
	}
	rawCfg.ExternalUI = profileDir + "/ui"

	SanitizeRawConfigForExport(rawCfg, profileDir)
	outBytes, err := yaml.Marshal(rawCfg)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	out := string(outBytes)
	if strings.Contains(out, "/data/user/0") || strings.Contains(out, "/sdcard/") {
		t.Fatalf("leaked Android absolute path:\n%s", out)
	}

	targetHome := t.TempDir()
	C.SetHomeDir(targetHome)
	reparsed, err := mihomoConfig.UnmarshalRawConfig(outBytes)
	if err != nil {
		t.Fatalf("re-unmarshal: %v", err)
	}
	if reparsed.ExternalUI != "" {
		t.Fatalf("ExternalUI not cleared: %q", reparsed.ExternalUI)
	}
	for k, p := range reparsed.ProxyProvider {
		if rp, ok := p["path"].(string); ok && rp != "" {
			res := C.Path.Resolve(rp)
			if !C.Path.IsSafePath(res) {
				t.Fatalf("proxy-provider %s unsafe path %q -> %q (home=%q)", k, rp, res, targetHome)
			}
		}
	}
	for k, p := range reparsed.RuleProvider {
		if rp, ok := p["path"].(string); ok && rp != "" {
			res := C.Path.Resolve(rp)
			if !C.Path.IsSafePath(res) {
				t.Fatalf("rule-provider %s unsafe path %q -> %q (home=%q)", k, rp, res, targetHome)
			}
		}
	}
	if _, ok := reparsed.RuleProvider["ext"]["path"]; ok {
		t.Fatalf("expected external absolute HTTP provider path deleted")
	}
	for _, ns := range reparsed.DNS.NameServer {
		if strings.EqualFold(ns, "system://") {
			t.Fatalf("system:// not stripped: %v", reparsed.DNS.NameServer)
		}
	}
	_ = filepath.Clean(targetHome)
}
