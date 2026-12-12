package connectivity

import (
	"encoding/json"
	"math"
	"os"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	C "github.com/metacubex/mihomo/constant"
)

const (
	pricingFileName     = "proxy-pricing.json"
	pricingMaxBytes     = 1024 * 1024
	pricingMinMult      = 0.05
	pricingMaxNodeMult  = 20.0
	pricingMaxCost      = 50.0
	pricingMinAdjFactor = 0.65
	pricingMaxAdjFactor = 1.80
)

type PricingTier string

const (
	PricingTierCheap     PricingTier = "cheap"
	PricingTierNormal    PricingTier = "normal"
	PricingTierExpensive PricingTier = "expensive"
)

type PricingSensitivity string

const (
	PricingSensitivityOff        PricingSensitivity = "off"
	PricingSensitivityLight      PricingSensitivity = "light"
	PricingSensitivityBalanced   PricingSensitivity = "balanced"
	PricingSensitivityAggressive PricingSensitivity = "aggressive"
)

// ProxyPricingConfig stores subscription tier pricing and per-node multipliers.
type ProxyPricingConfig struct {
	V                     int                    `json:"v"`
	Enabled               bool                   `json:"enabled"`
	Sensitivity           PricingSensitivity     `json:"sensitivity"`
	SubscriptionTiers     map[string]PricingTier `json:"subscriptionTiers,omitempty"`
	SubscriptionNameTiers map[string]PricingTier `json:"subscriptionNameTiers,omitempty"`
	NodeSources           map[string]string      `json:"nodeSources,omitempty"`
	NodeMultipliers       map[string]float64     `json:"nodeMultipliers,omitempty"`
	UpdatedAt             int64                  `json:"updatedAt,omitempty"`
}

type rawPricingConfig struct {
	V                     int                `json:"v"`
	Enabled               *bool              `json:"enabled"`
	Sensitivity           string             `json:"sensitivity"`
	SubscriptionTiers     map[string]string  `json:"subscriptionTiers"`
	SubscriptionNameTiers map[string]string  `json:"subscriptionNameTiers"`
	NodeSources           map[string]string  `json:"nodeSources"`
	NodeMultipliers       map[string]float64 `json:"nodeMultipliers"`
	UpdatedAt             int64              `json:"updatedAt"`
}

func defaultPricingConfig() ProxyPricingConfig {
	return ProxyPricingConfig{
		V:           1,
		Enabled:     true,
		Sensitivity: PricingSensitivityBalanced,
	}
}

func normalizePricingTier(raw string) (PricingTier, bool) {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case string(PricingTierCheap):
		return PricingTierCheap, true
	case string(PricingTierNormal):
		return PricingTierNormal, true
	case string(PricingTierExpensive):
		return PricingTierExpensive, true
	default:
		return "", false
	}
}

func normalizePricingSensitivity(raw string) PricingSensitivity {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case string(PricingSensitivityOff):
		return PricingSensitivityOff
	case string(PricingSensitivityLight):
		return PricingSensitivityLight
	case string(PricingSensitivityBalanced):
		return PricingSensitivityBalanced
	case string(PricingSensitivityAggressive):
		return PricingSensitivityAggressive
	default:
		return PricingSensitivityBalanced
	}
}

func clampMultiplier(v float64) (float64, bool) {
	if math.IsNaN(v) || math.IsInf(v, 0) || v <= 0 {
		return 0, false
	}
	if v < pricingMinMult {
		v = pricingMinMult
	} else if v > pricingMaxNodeMult {
		v = pricingMaxNodeMult
	}
	rounded := math.Round(v*100.0) / 100.0
	if rounded < pricingMinMult {
		rounded = pricingMinMult
	}
	return rounded, true
}

func sanitizePricingConfig(raw rawPricingConfig) ProxyPricingConfig {
	cfg := defaultPricingConfig()
	if raw.V > 0 {
		cfg.V = raw.V
	}
	if raw.Enabled != nil {
		cfg.Enabled = *raw.Enabled
	}
	if raw.Sensitivity != "" {
		cfg.Sensitivity = normalizePricingSensitivity(raw.Sensitivity)
	}
	if raw.UpdatedAt > 0 {
		cfg.UpdatedAt = raw.UpdatedAt
	}

	if len(raw.SubscriptionTiers) > 0 {
		tiers := make(map[string]PricingTier)
		for k, v := range raw.SubscriptionTiers {
			key := strings.TrimSpace(k)
			if key == "" {
				continue
			}
			if tier, ok := normalizePricingTier(v); ok && tier != PricingTierNormal {
				tiers[key] = tier
			}
		}
		if len(tiers) > 0 {
			cfg.SubscriptionTiers = tiers
		}
	}

	if len(raw.SubscriptionNameTiers) > 0 {
		nameTiers := make(map[string]PricingTier)
		for k, v := range raw.SubscriptionNameTiers {
			key := strings.TrimSpace(k)
			if key == "" {
				continue
			}
			if tier, ok := normalizePricingTier(v); ok && tier != PricingTierNormal {
				nameTiers[key] = tier
			}
		}
		if len(nameTiers) > 0 {
			cfg.SubscriptionNameTiers = nameTiers
		}
	}

	if len(raw.NodeSources) > 0 {
		sources := make(map[string]string)
		for k, v := range raw.NodeSources {
			key := strings.TrimSpace(k)
			val := strings.TrimSpace(v)
			if key == "" || val == "" {
				continue
			}
			sources[key] = val
		}
		if len(sources) > 0 {
			cfg.NodeSources = sources
		}
	}

	if len(raw.NodeMultipliers) > 0 {
		mults := make(map[string]float64)
		for k, v := range raw.NodeMultipliers {
			key := strings.TrimSpace(k)
			if key == "" {
				continue
			}
			if clamped, ok := clampMultiplier(v); ok && math.Abs(clamped-1.0) >= 0.005 {
				mults[key] = clamped
			}
		}
		if len(mults) > 0 {
			cfg.NodeMultipliers = mults
		}
	}

	return cfg
}

func tierFactor(tier PricingTier) float64 {
	switch tier {
	case PricingTierCheap:
		return 0.5
	case PricingTierExpensive:
		return 2.5
	default:
		return 1.0
	}
}

func sensitivityBaseBeta(s PricingSensitivity) float64 {
	switch s {
	case PricingSensitivityLight:
		return 0.12
	case PricingSensitivityBalanced:
		return 0.22
	case PricingSensitivityAggressive:
		return 0.35
	default:
		return 0.0
	}
}

func profileBetaScale(profile ScoreProfile) float64 {
	switch profile {
	case ScoreProfileGoogle:
		return 0.6
	case ScoreProfileDownload:
		return 1.5
	default:
		return 1.0
	}
}

// ResolveCostFactor computes tierFactor * nodeMultiplier for a proxy name.
func (cfg ProxyPricingConfig) ResolveCostFactor(proxyName string) float64 {
	if proxyName == "" {
		return 1.0
	}
	tier := PricingTierNormal
	resolved := false

	if uid := cfg.NodeSources[proxyName]; uid != "" {
		if t, ok := cfg.SubscriptionTiers[uid]; ok {
			tier = t
			resolved = true
		}
	}
	if !resolved && len(cfg.SubscriptionNameTiers) > 0 {
		bestMark := ""
		bestLen := 0
		var bestTier PricingTier
		for mark, t := range cfg.SubscriptionNameTiers {
			if mark == "" || !strings.Contains(proxyName, mark) {
				continue
			}
			l := utf8.RuneCountInString(mark)
			if l > bestLen || (l == bestLen && mark < bestMark) {
				bestLen = l
				bestMark = mark
				bestTier = t
			}
		}
		if bestLen > 0 {
			tier = bestTier
		}
	}

	mult := 1.0
	if rawMult, ok := cfg.NodeMultipliers[proxyName]; ok {
		if clamped, valid := clampMultiplier(rawMult); valid {
			mult = clamped
		}
	}

	cost := tierFactor(tier) * mult
	if cost < pricingMinMult {
		return pricingMinMult
	}
	if cost > pricingMaxCost {
		return pricingMaxCost
	}
	return cost
}

// ApplyCostAdjustment scales quality effective delay by costFactor^(beta * profileScale).
func (cfg ProxyPricingConfig) ApplyCostAdjustment(
	qualityDelayMs float64,
	costFactor float64,
	hasSamples bool,
	profile ScoreProfile,
) float64 {
	if !cfg.Enabled || cfg.Sensitivity == PricingSensitivityOff {
		return qualityDelayMs
	}
	if math.IsNaN(costFactor) || math.IsInf(costFactor, 0) || costFactor <= 0 || math.Abs(costFactor-1.0) < 1e-9 {
		return qualityDelayMs
	}
	beta := sensitivityBaseBeta(cfg.Sensitivity) * profileBetaScale(profile)
	if beta <= 0 {
		return qualityDelayMs
	}
	adj := math.Pow(costFactor, beta)
	if !hasSamples && adj < 1.0 {
		adj = 1.0
	}
	if adj < pricingMinAdjFactor {
		adj = pricingMinAdjFactor
	} else if adj > pricingMaxAdjFactor {
		adj = pricingMaxAdjFactor
	}
	total := qualityDelayMs * adj
	if total < 10.0 {
		return 10.0
	}
	return total
}

var (
	pricingMu           sync.Mutex
	pricingCachePath    string
	pricingCacheModTime time.Time
	pricingCacheSize    int64
	pricingCacheLoaded  bool
	pricingCacheConfig  ProxyPricingConfig
	pricingTestOverride *ProxyPricingConfig
)

func pricingFilePath() string {
	return C.Path.Resolve(pricingFileName)
}

func loadPricingConfig() ProxyPricingConfig {
	pricingMu.Lock()
	defer pricingMu.Unlock()

	if pricingTestOverride != nil {
		return *pricingTestOverride
	}

	path := pricingFilePath()
	info, err := os.Stat(path)
	if err != nil {
		pricingCachePath = path
		pricingCacheModTime = time.Time{}
		pricingCacheSize = 0
		pricingCacheLoaded = true
		pricingCacheConfig = defaultPricingConfig()
		return pricingCacheConfig
	}

	if pricingCacheLoaded &&
		pricingCachePath == path &&
		pricingCacheSize == info.Size() &&
		pricingCacheModTime.Equal(info.ModTime()) {
		return pricingCacheConfig
	}

	cfg := defaultPricingConfig()
	if info.Size() > 0 && info.Size() <= pricingMaxBytes {
		if rawBytes, readErr := os.ReadFile(path); readErr == nil && len(rawBytes) > 0 {
			var parsed rawPricingConfig
			if json.Unmarshal(rawBytes, &parsed) == nil {
				cfg = sanitizePricingConfig(parsed)
			}
		}
	}

	pricingCachePath = path
	pricingCacheModTime = info.ModTime()
	pricingCacheSize = info.Size()
	pricingCacheLoaded = true
	pricingCacheConfig = cfg
	return cfg
}

// ResetPricingCache clears the cached pricing config (mainly for tests).
func ResetPricingCache() {
	pricingMu.Lock()
	defer pricingMu.Unlock()
	pricingCachePath = ""
	pricingCacheModTime = time.Time{}
	pricingCacheSize = 0
	pricingCacheLoaded = false
	pricingCacheConfig = defaultPricingConfig()
	pricingTestOverride = nil
}

// SetPricingConfigForTest overrides the pricing config in unit tests.
func SetPricingConfigForTest(cfg *ProxyPricingConfig) {
	pricingMu.Lock()
	defer pricingMu.Unlock()
	if cfg == nil {
		pricingTestOverride = nil
		return
	}
	copyCfg := *cfg
	pricingTestOverride = &copyCfg
}
