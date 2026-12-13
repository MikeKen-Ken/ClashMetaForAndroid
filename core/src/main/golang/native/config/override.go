package config

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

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
	persistOverrideMu      sync.Mutex
	persistOverridePath    string
	persistOverrideModTime time.Time
	persistOverrideSize    int64
	persistOverrideExists  bool
	persistOverrideLoaded  bool
	persistOverrideCache   = defaultPersistOverride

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
		defer persistOverrideMu.Unlock()
		path := overridePersistPath()
		info, statErr := os.Stat(path)
		if statErr != nil {
			persistOverridePath = path
			persistOverrideExists = false
			persistOverrideModTime = time.Time{}
			persistOverrideSize = 0
			persistOverrideLoaded = true
			persistOverrideCache = defaultPersistOverride
			return defaultPersistOverride
		}
		if persistOverrideLoaded &&
			persistOverrideExists &&
			persistOverridePath == path &&
			persistOverrideSize == info.Size() &&
			persistOverrideModTime.Equal(info.ModTime()) {
			return persistOverrideCache
		}
		buf, err := os.ReadFile(path)
		persistOverridePath = path
		if err != nil {
			persistOverrideExists = false
			persistOverrideModTime = time.Time{}
			persistOverrideSize = 0
			persistOverrideLoaded = true
			persistOverrideCache = defaultPersistOverride
			return defaultPersistOverride
		}
		persistOverrideExists = true
		persistOverrideModTime = info.ModTime()
		persistOverrideSize = info.Size()
		persistOverrideLoaded = true
		persistOverrideCache = string(buf)
		return persistOverrideCache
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
		path := overridePersistPath()
		if err := writePersistOverrideAtomically(path, content); err != nil {
			log.Errorln("Persist override write failed (%s): %v", path, err)
		} else if info, statErr := os.Stat(path); statErr == nil {
			persistOverridePath = path
			persistOverrideExists = true
			persistOverrideModTime = info.ModTime()
			persistOverrideSize = info.Size()
			persistOverrideCache = content
			persistOverrideLoaded = true
		} else {
			persistOverrideLoaded = false
		}
		persistOverrideMu.Unlock()
	case OverrideSlotSession:
		sessionOverrideMu.Lock()
		sessionOverride = content
		applyAutoDelayFromSession(content)
		// Apply log-level immediately so changing level in UI takes effect without reloading config
		var o sessionOverrideLogLevel
		if err := json.Unmarshal([]byte(content), &o); err == nil && o.LogLevel != nil {
			levelText := strings.ToLower(strings.TrimSpace(*o.LogLevel))
			if level, ok := log.LogLevelMapping[levelText]; ok {
				log.SetLevel(level)
			}
		}
		sessionOverrideMu.Unlock()
	}
}

func ClearOverride(slot OverrideSlot) {
	switch slot {
	case OverrideSlotPersist:
		persistOverrideMu.Lock()
		path := overridePersistPath()
		_ = os.Remove(path)
		persistOverridePath = path
		persistOverrideExists = false
		persistOverrideModTime = time.Time{}
		persistOverrideSize = 0
		persistOverrideCache = defaultPersistOverride
		persistOverrideLoaded = true
		persistOverrideMu.Unlock()
	case OverrideSlotSession:
		sessionOverrideMu.Lock()
		sessionOverride = defaultSessionOverride
		tunnel.SetAutoDelayDetection(false, 5)
		sessionOverrideMu.Unlock()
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
