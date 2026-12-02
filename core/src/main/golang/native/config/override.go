package config

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
)

type OverrideSlot int

const (
	OverrideSlotPersist OverrideSlot = iota
	OverrideSlotSession
)

const defaultPersistOverride = `{}`
const defaultSessionOverride = `{}`

var (
	persistOverrideMu sync.Mutex
	sessionOverrideMu sync.RWMutex
	sessionOverride   = defaultSessionOverride
)

// sessionOverrideLogLevel is used to apply log-level from session override immediately
type sessionOverrideLogLevel struct {
	LogLevel *string `json:"log-level"`
}

func overridePersistPath() string {
	return constant.Path.Resolve("override.json")
}

func ReadOverride(slot OverrideSlot) string {
	switch slot {
	case OverrideSlotPersist:
		persistOverrideMu.Lock()
		buf, err := os.ReadFile(overridePersistPath())
		persistOverrideMu.Unlock()
		if err != nil {
			return defaultPersistOverride
		}

		return string(buf)
	case OverrideSlotSession:
		sessionOverrideMu.RLock()
		content := sessionOverride
		sessionOverrideMu.RUnlock()
		return content
	}

	return ""
}

func writePersistOverrideAtomically(path string, content string) error {
	temporary, err := os.CreateTemp(filepath.Dir(path), ".override-*.tmp")
	if err != nil {
		return err
	}
	temporaryPath := temporary.Name()
	defer os.Remove(temporaryPath)

	if err := temporary.Chmod(0o600); err != nil {
		_ = temporary.Close()
		return err
	}
	if _, err := temporary.Write([]byte(content)); err != nil {
		_ = temporary.Close()
		return err
	}
	if err := temporary.Sync(); err != nil {
		_ = temporary.Close()
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	return os.Rename(temporaryPath, path)
}

func WriteOverride(slot OverrideSlot, content string) {
	switch slot {
	case OverrideSlotPersist:
		persistOverrideMu.Lock()
		_ = writePersistOverrideAtomically(overridePersistPath(), content)
		persistOverrideMu.Unlock()
	case OverrideSlotSession:
		sessionOverrideMu.Lock()
		sessionOverride = content
		sessionOverrideMu.Unlock()
		applyAutoDelayFromSession(content)
		// Apply log-level immediately so changing level in UI takes effect without reloading config
		var o sessionOverrideLogLevel
		if err := json.Unmarshal([]byte(content), &o); err == nil && o.LogLevel != nil {
			levelText := strings.ToLower(strings.TrimSpace(*o.LogLevel))
			if level, ok := log.LogLevelMapping[levelText]; ok {
				log.SetLevel(level)
			}
		}
	}
}

func ClearOverride(slot OverrideSlot) {
	switch slot {
	case OverrideSlotPersist:
		persistOverrideMu.Lock()
		_ = os.Remove(overridePersistPath())
		persistOverrideMu.Unlock()
	case OverrideSlotSession:
		sessionOverrideMu.Lock()
		sessionOverride = defaultSessionOverride
		sessionOverrideMu.Unlock()
		tunnel.SetAutoDelayDetection(false, 5)
	}
}

func applyAutoDelayFromSession(content string) {
	var session struct {
		Enabled *bool `json:"auto-delay-detection"`
		Minutes *int  `json:"auto-delay-detection-interval-minutes"`
	}
	if err := json.Unmarshal([]byte(content), &session); err != nil {
		tunnel.SetAutoDelayDetection(false, 5)
		return
	}
	enabled := session.Enabled != nil && *session.Enabled
	minutes := 5
	if session.Minutes != nil && *session.Minutes > 0 {
		minutes = *session.Minutes
	}
	tunnel.SetAutoDelayDetection(enabled, minutes)
}
