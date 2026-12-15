package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	mihomoConfig "github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"gopkg.in/yaml.v3"
)

func TestSanitizeRawConfigForExportStripsAndroidPathsAndPassesSafePathCheck(t *testing.T) {
	tmpDir := t.TempDir()
	profileDir := filepath.Join(tmpDir, "data", "user", "0", "com.example.clash", "files", "imported", "test-uuid")
	if err := os.MkdirAll(profileDir, 0o755); err != nil {
		t.Fatalf("mkdir profileDir: %v", err)
	}

	inputYAML := `
mixed-port: 7890
mode: rule
dns:
  enable: false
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
    url: "https://example.com/sub.yaml"
    path: "./proxies/sub1.yaml"
    interval: 3600
  sub2:
    type: http
    url: "https://example.com/sub2.yaml"
    interval: 3600
rule-providers:
  ads:
    type: http
    behavior: domain
    url: "https://example.com/ads.yaml"
    path: "./ruleset/ads.yaml"
    interval: 86400
  ext_abs:
    type: http
    behavior: classical
    url: "https://example.com/ext.yaml"
    path: "/sdcard/Download/ext.yaml"
    interval: 86400
  local_file:
    type: file
    behavior: domain
    path: "./ruleset/local.yaml"
rules:
  - RULE-SET,ads,REJECT
  - MATCH,Proxy
`
	if err := os.WriteFile(filepath.Join(profileDir, "config.yaml"), []byte(inputYAML), 0o644); err != nil {
		t.Fatalf("write config.yaml: %v", err)
	}

	rawCfg, _, err := UnmarshalAndPatch(profileDir)
	if err != nil {
		t.Fatalf("UnmarshalAndPatch failed: %v", err)
	}
	// Simulate external-ui populated by patchGeneral when external-controller is active.
	rawCfg.ExternalUI = profileDir + "/ui"

	SanitizeRawConfigForExport(rawCfg, profileDir)

	marshaled, err := yaml.Marshal(rawCfg)
	if err != nil {
		t.Fatalf("yaml.Marshal failed: %v", err)
	}
	out := string(marshaled)

	normalizedProfileDir := strings.ReplaceAll(profileDir, "\\", "/")
	if strings.Contains(out, normalizedProfileDir) || strings.Contains(out, profileDir) {
		t.Fatalf("exported YAML still contains Android profileDir path:\n%s", out)
	}
	if strings.Contains(out, "/sdcard/") {
		t.Fatalf("exported YAML still contains external absolute path:\n%s", out)
	}

	// Re-parse under an unrelated target home directory (simulating iOS Clash Mi sandbox,
	// which runs WITHOUT features.CMFA) and strictly verify every provider path is a safe
	// subpath of targetHome.
	targetHome := t.TempDir()
	C.SetHomeDir(targetHome)

	reparsed, err := mihomoConfig.UnmarshalRawConfig(marshaled)
	if err != nil {
		t.Fatalf("re-unmarshal exported YAML failed: %v", err)
	}
	if reparsed.ExternalUI != "" {
		t.Fatalf("expected ExternalUI cleared, got %q", reparsed.ExternalUI)
	}
	assertSafeForNonCmfa := func(kind, name, rawPath string) {
		t.Helper()
		if strings.HasPrefix(rawPath, "/") || strings.Contains(rawPath, "..") {
			t.Fatalf("%s %q has unsafe path %q", kind, name, rawPath)
		}
		resolved := C.Path.Resolve(rawPath)
		rel, err := filepath.Rel(targetHome, resolved)
		if err != nil || strings.HasPrefix(rel, "..") || filepath.IsAbs(rel) {
			t.Fatalf("%s %q path %q (resolved %q) escapes targetHome %q (rel=%q, err=%v)", kind, name, rawPath, resolved, targetHome, rel, err)
		}
	}
	for name, p := range reparsed.ProxyProvider {
		if rawPath, ok := p["path"].(string); ok && rawPath != "" {
			assertSafeForNonCmfa("proxy-provider", name, rawPath)
		}
	}
	for name, p := range reparsed.RuleProvider {
		if rawPath, ok := p["path"].(string); ok && rawPath != "" {
			assertSafeForNonCmfa("rule-provider", name, rawPath)
		}
	}
	if _, ok := reparsed.RuleProvider["ext_abs"]["path"]; ok {
		t.Fatalf("expected external absolute HTTP provider path to be deleted, got %v", reparsed.RuleProvider["ext_abs"]["path"])
	}
	if localPath, _ := reparsed.RuleProvider["local_file"]["path"].(string); localPath != "./providers/ruleset/local.yaml" {
		t.Fatalf("expected local file provider path sanitized to relative path, got %q", localPath)
	}
	for _, ns := range reparsed.DNS.NameServer {
		if strings.EqualFold(strings.TrimSpace(ns), "system://") {
			t.Fatalf("expected auto-appended system:// DNS to be stripped from exported YAML, got %v", reparsed.DNS.NameServer)
		}
	}
}
