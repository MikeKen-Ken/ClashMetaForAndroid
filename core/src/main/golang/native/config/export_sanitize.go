package config

import (
	"path"
	"strings"

	"cfa/native/common"

	"github.com/metacubex/mihomo/config"
)

// SanitizeRawConfigForExport strips Android-private absolute paths and
// Android-only runtime side effects from a patched RawConfig before serializing
// it for cross-device sharing (e.g. LAN/IPv6 QR import to iOS Clash Mi or
// WebDAV sync to desktop).
//
// Background: patchProviders rewrites every rule-provider/proxy-provider path
// into `<profileDir>/providers/...` (e.g. `/data/user/0/...`), and patchGeneral
// rewrites external-ui into `<profileDir>/ui`. Non-CMFA mihomo builds (such as
// iOS Clash Mi and desktop mihomo) enforce C.Path.IsSafePath and immediately
// reject absolute paths outside their own homeDir.
func SanitizeRawConfigForExport(cfg *config.RawConfig, profileDir string) {
	if cfg == nil {
		return
	}

	cleanProfileDir := strings.TrimRight(strings.ReplaceAll(strings.TrimSpace(profileDir), "\\", "/"), "/")

	forEachProviders(cfg, func(_ int, _ int, _ string, provider map[string]any, prefix string) {
		rawPath, _ := provider["path"].(string)
		trimmed := strings.TrimSpace(rawPath)
		if trimmed == "" {
			return
		}

		normalized := strings.ReplaceAll(trimmed, "\\", "/")
		providerType, _ := provider["type"].(string)
		hasURL := false
		if u, ok := provider["url"].(string); ok && strings.TrimSpace(u) != "" {
			hasURL = true
		}

		// Remote HTTP providers do not need a source-device cache path: omitting `path`
		// lets the receiving mihomo client derive a sandbox-safe hash path under its own
		// homeDir and avoids carrying over Android paths (including external paths
		// rewritten under `<profileDir>/providers/...` by patchProviders).
		if strings.EqualFold(strings.TrimSpace(providerType), "http") && hasURL {
			delete(provider, "path")
			return
		}

		if cleanProfileDir != "" && strings.HasPrefix(normalized, cleanProfileDir+"/") {
			rel := strings.TrimPrefix(normalized, cleanProfileDir+"/")
			safeRel := common.ResolveAsRoot(rel)
			if safeRel == "" || hasDriveSegment(safeRel) {
				delete(provider, "path")
			} else {
				provider["path"] = "./" + safeRel
			}
			return
		}

		if isUnsafeExportPath(normalized) {
			if strings.EqualFold(strings.TrimSpace(providerType), "http") || hasURL {
				// Let the receiving mihomo client derive a safe cache path under its own homeDir.
				delete(provider, "path")
			} else {
				safeRel := common.ResolveAsRoot(path.Base(normalized))
				if safeRel != "" && !hasDriveSegment(safeRel) {
					provider["path"] = "./providers/" + prefix + "/" + safeRel
				} else {
					delete(provider, "path")
				}
			}
			return
		}

		safeRel := common.ResolveAsRoot(normalized)
		if safeRel != "" && !hasDriveSegment(safeRel) {
			provider["path"] = "./" + safeRel
		} else {
			delete(provider, "path")
		}
	})

	if ui := strings.TrimSpace(cfg.ExternalUI); ui != "" {
		normalizedUI := strings.ReplaceAll(ui, "\\", "/")
		if (cleanProfileDir != "" && (normalizedUI == cleanProfileDir || strings.HasPrefix(normalizedUI, cleanProfileDir+"/"))) ||
			isUnsafeExportPath(normalizedUI) {
			cfg.ExternalUI = ""
		}
	}

	// patchDns appends "system://" when AppendSystemDNS is true; on iOS/desktop
	// sandboxes "system://" may fail or stall when real upstream DNS servers are
	// already present. Drop only the auto-appended trailing "system://" entry.
	if cfg.ClashForAndroid.AppendSystemDNS && len(cfg.DNS.NameServer) > 1 {
		lastIdx := len(cfg.DNS.NameServer) - 1
		if strings.EqualFold(strings.TrimSpace(cfg.DNS.NameServer[lastIdx]), "system://") {
			cfg.DNS.NameServer = cfg.DNS.NameServer[:lastIdx]
		}
	}

	sanitizeTailscaleForExport(cfg)
}

func isUnsafeExportPath(p string) bool {
	if strings.HasPrefix(p, "/") {
		return true
	}
	if hasDriveSegment(p) {
		return true
	}
	for _, seg := range strings.Split(p, "/") {
		if seg == ".." {
			return true
		}
	}
	return false
}

func hasDriveSegment(p string) bool {
	for _, seg := range strings.Split(p, "/") {
		if len(seg) >= 2 && seg[1] == ':' && ((seg[0] >= 'a' && seg[0] <= 'z') || (seg[0] >= 'A' && seg[0] <= 'Z')) {
			return true
		}
	}
	return false
}
