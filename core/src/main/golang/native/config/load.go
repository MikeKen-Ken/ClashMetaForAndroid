package config

import (
	"encoding/json"
	"os"
	P "path"
	"runtime"
	"sync"
	"sync/atomic"

	"cfa/native/app"
	"cfa/native/connectivity"
	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/log"
)

var (
	loadMu  sync.Mutex
	loadGen atomic.Uint64
)

func UnmarshalAndPatch(profilePath string) (*config.RawConfig, ProcessedConfigMeta, error) {
	configPath := P.Join(profilePath, "config.yaml")

	configData, err := os.ReadFile(configPath)
	if err != nil {
		return nil, ProcessedConfigMeta{}, err
	}

	rawConfig, err := config.UnmarshalRawConfig(configData)
	if err != nil {
		return nil, ProcessedConfigMeta{}, err
	}

	meta, err := process(rawConfig, profilePath)
	if err != nil {
		return nil, ProcessedConfigMeta{}, err
	}

	// 启动/重载即按历史积分排 url-test/fallback，无需先点测速。
	connectivity.ApplyProxyOrderToRawConfig(rawConfig)

	return rawConfig, meta, nil
}

func Parse(rawConfig *config.RawConfig) (*config.Config, error) {
	cfg, err := config.ParseRawConfig(rawConfig)
	if err != nil {
		return nil, err
	}

	return cfg, nil
}

func Load(path string) error {
	return loadProfile(path)
}

// LoadWithManualConnectivityOrder reloads a profile and applies connectivity score order.
// Do not call this after an in-session delay test while the VPN is up: ApplyConfig
// suspends the tunnel, recreates adapters (wiping delay results), and resets DNS.
func LoadWithManualConnectivityOrder(path string) error {
	return loadProfile(path)
}

func loadProfile(path string) error {
	gen := loadGen.Add(1)
	rawCfg, meta, err := UnmarshalAndPatch(path)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())
		return err
	}

	return loadRawConfig(rawCfg, meta, path, gen)
}

func loadRawConfig(rawCfg *config.RawConfig, meta ProcessedConfigMeta, path string, gen uint64) error {
	if loadGen.Load() != gen {
		log.Infoln("Load %s aborted: superseded", path)
		return nil
	}

	cfg, err := Parse(rawCfg)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	loadMu.Lock()
	defer loadMu.Unlock()

	if loadGen.Load() != gen {
		destroyProviders(cfg)
		log.Infoln("Load %s aborted before apply: superseded", path)
		return nil
	}

	applyProcessedConfigMeta(meta)

	// like hub.Parse()
	tunnel.StopConnectivityMaintenance()
	tunnel.StopStartupDelayTest()
	// Pin the new groups before they carry any traffic, then once more after the
	// apply in case applying the config touched a selection.
	selections := savedProxySelections()
	tunnel.RestoreSelections(cfg.Proxies, selections)
	hub.ApplyConfig(cfg)
	for group, name := range selections {
		tunnel.RestoreSelection(group, name)
	}

	tunnel.ApplyStartupAutoGroupOrder()
	tunnel.StartConnectivityMaintenance()
	tunnel.StartStartupDelayTest()

	app.ApplySubtitlePattern(rawCfg.ClashForAndroid.UiSubtitlePattern)

	runtime.GC()

	return nil
}

type persistProxySelections struct {
	ProxySelections map[string]string `json:"proxy-selections"`
}

// savedProxySelections returns the pins ConfigurationModule wrote into the
// persist override before this load. Empty names are ignored.
func savedProxySelections() map[string]string {
	raw := ReadOverride(OverrideSlotPersist)
	var o persistProxySelections
	if err := json.Unmarshal([]byte(raw), &o); err != nil || o.ProxySelections == nil {
		return nil
	}
	selections := make(map[string]string, len(o.ProxySelections))
	for group, name := range o.ProxySelections {
		if name != "" {
			selections[group] = name
		}
	}
	return selections
}

func LoadDefault() {
	loadGen.Add(1)

	cfg, err := config.Parse([]byte{})
	if err != nil {
		panic(err.Error())
	}

	loadMu.Lock()
	defer loadMu.Unlock()

	tunnel.StopConnectivityMaintenance()
	tunnel.StopStartupDelayTest()
	tunnel.SetNonProxyMode(false)
	hub.ApplyConfig(cfg)
}
