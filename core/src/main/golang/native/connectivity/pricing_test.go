package connectivity

import (
	"math"
	"os"
	"path/filepath"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

func TestResolveCostFactorAndLongestMarkFallback(t *testing.T) {
	cfg := ProxyPricingConfig{
		V:           1,
		Enabled:     true,
		Sensitivity: PricingSensitivityBalanced,
		SubscriptionTiers: map[string]PricingTier{
			"sub_cheap":     PricingTierCheap,
			"sub_expensive": PricingTierExpensive,
		},
		SubscriptionNameTiers: map[string]PricingTier{
			"VIP":     PricingTierNormal,
			"VIP Pro": PricingTierExpensive,
			"✅":       PricingTierCheap,
		},
		NodeSources: map[string]string{
			"🇯🇵 ✅ 01":   "sub_cheap",
			"🇯🇵 游戏 01":  "sub_expensive",
			"🇭🇰 VIP 01": "sub_missing",
		},
		NodeMultipliers: map[string]float64{
			"🇯🇵 游戏 01": 3.0,
		},
	}

	if got := cfg.ResolveCostFactor("🇯🇵 ✅ 01"); math.Abs(got-0.5) > 1e-9 {
		t.Fatalf("cheap node costFactor = %v, want 0.5", got)
	}
	if got := cfg.ResolveCostFactor("🇯🇵 游戏 01"); math.Abs(got-7.5) > 1e-9 {
		t.Fatalf("expensive 3x node costFactor = %v, want 7.5", got)
	}
	// NodeSources points to missing sub; falls back to longest mark in SubscriptionNameTiers.
	if got := cfg.ResolveCostFactor("🇺🇸 VIP Pro 01"); math.Abs(got-2.5) > 1e-9 {
		t.Fatalf("longest mark costFactor = %v, want 2.5", got)
	}
	if got := cfg.ResolveCostFactor("🇸🇬 Unknown 01"); math.Abs(got-1.0) > 1e-9 {
		t.Fatalf("default costFactor = %v, want 1.0", got)
	}
}

func TestPricingCrossLanguageParityVectors(t *testing.T) {
	cfg := ProxyPricingConfig{
		V:           1,
		Enabled:     true,
		Sensitivity: PricingSensitivityBalanced,
	}

	// Vector 1: quality=100, cost=0.5, balanced, Default => 100 * 0.5^0.14
	v1 := cfg.ApplyCostAdjustment(100.0, 0.5, true, ScoreProfileDefault)
	want1 := 100.0 * math.Pow(0.5, 0.14)
	if math.Abs(v1-want1) > 1e-6 {
		t.Fatalf("v1=%v, want %v", v1, want1)
	}

	// Vector 2: quality=100, cost=7.5, balanced, Google (scale 0.6 => beta=0.084)
	v2 := cfg.ApplyCostAdjustment(100.0, 7.5, true, ScoreProfileGoogle)
	want2 := 100.0 * math.Pow(7.5, 0.084)
	if math.Abs(v2-want2) > 1e-6 {
		t.Fatalf("v2=%v, want %v", v2, want2)
	}

	// Vector 3: quality=100, cost=7.5, aggressive (beta=0.24), Download (scale=1.5 => beta=0.36)
	// Clamped to 1.50 => 150.0
	agg := ProxyPricingConfig{V: 1, Enabled: true, Sensitivity: PricingSensitivityAggressive}
	v3 := agg.ApplyCostAdjustment(100.0, 7.5, true, ScoreProfileDownload)
	if math.Abs(v3-150.0) > 1e-6 {
		t.Fatalf("v3=%v, want 150.0", v3)
	}

	// Vector 3b: lower clamp 0.05 under aggressive Download clamps to 0.80 => 80.0
	v3b := agg.ApplyCostAdjustment(100.0, 0.05, true, ScoreProfileDownload)
	if math.Abs(v3b-80.0) > 1e-6 {
		t.Fatalf("v3b=%v, want 80.0", v3b)
	}

	// Vector 4: cold-start guard (untested cheap node does not get discount)
	v4 := cfg.ApplyCostAdjustment(400.0, 0.5, false, ScoreProfileDefault)
	if math.Abs(v4-400.0) > 1e-6 {
		t.Fatalf("v4=%v, want 400.0", v4)
	}
	// Untested expensive node is still deprioritized
	v5 := cfg.ApplyCostAdjustment(400.0, 2.5, false, ScoreProfileDefault)
	want5 := 400.0 * math.Pow(2.5, 0.14)
	if math.Abs(v5-want5) > 1e-6 {
		t.Fatalf("v5=%v, want %v", v5, want5)
	}
}

func TestCheapWinsOnCloseScoreExpensiveWinsOnGapOrInstability(t *testing.T) {
	nowSec := time.Now().Unix()
	cfg := ProxyPricingConfig{
		V:           1,
		Enabled:     true,
		Sensitivity: PricingSensitivityBalanced,
		SubscriptionTiers: map[string]PricingTier{
			"cheap_sub":     PricingTierCheap,
			"expensive_sub": PricingTierExpensive,
		},
		NodeSources: map[string]string{
			"cheap-node":     "cheap_sub",
			"expensive-node": "expensive_sub",
		},
	}

	// Close quality: cheap ~120ms vs expensive ~105ms => cheap wins
	ctxClose := ScoreContext{
		byProxy: map[string]WeightedStats{
			"cheap-node":     {Success: 20, DelaySum: 20 * 120},
			"expensive-node": {Success: 20, DelaySum: 20 * 105},
		},
		priorDelayMs: 400,
		nowSec:       nowSec,
		pricing:      cfg,
	}
	if ctxClose.ScoreFor("cheap-node") <= ctxClose.ScoreFor("expensive-node") {
		t.Fatalf("expected cheap-node to beat expensive-node when scores are close: cheap=%v expensive=%v",
			ctxClose.EffectiveDelayFor("cheap-node"), ctxClose.EffectiveDelayFor("expensive-node"))
	}

	// DisplayedEffectiveDelayMs stays pure quality, while DisplayedScoreForGroup reflects sort score.
	if got := ctxClose.DisplayedEffectiveDelayMsForGroup("cheap-node", "Auto"); got < 110 || got > 250 {
		t.Fatalf("unexpected quality delay for cheap-node: %d", got)
	}
	if ctxClose.DisplayedScoreForGroup("cheap-node", "Auto") <= ctxClose.DisplayedScoreForGroup("expensive-node", "Auto") {
		t.Fatalf("expected cheap-node displayed score > expensive-node: %d vs %d",
			ctxClose.DisplayedScoreForGroup("cheap-node", "Auto"),
			ctxClose.DisplayedScoreForGroup("expensive-node", "Auto"))
	}

	// Large gap: cheap ~320ms vs expensive ~80ms => expensive wins
	ctxGap := ScoreContext{
		byProxy: map[string]WeightedStats{
			"cheap-node":     {Success: 20, DelaySum: 20 * 320},
			"expensive-node": {Success: 20, DelaySum: 20 * 80},
		},
		priorDelayMs: 400,
		nowSec:       nowSec,
		pricing:      cfg,
	}
	if ctxGap.ScoreFor("expensive-node") <= ctxGap.ScoreFor("cheap-node") {
		t.Fatalf("expected expensive-node to win on large quality gap")
	}

	// Instability: cheap has recent consecutive failure (+600ms) => expensive wins
	ctxUnstable := ScoreContext{
		byProxy: map[string]WeightedStats{
			"cheap-node": {
				Success:             20,
				DelaySum:            20 * 110,
				ConsecutiveFailures: 1,
				LastFailureAt:       nowSec - 60,
				LastSuccessAt:       nowSec - 120,
			},
			"expensive-node": {Success: 20, DelaySum: 20 * 110},
		},
		priorDelayMs: 400,
		nowSec:       nowSec,
		pricing:      cfg,
	}
	if ctxUnstable.ScoreFor("expensive-node") <= ctxUnstable.ScoreFor("cheap-node") {
		t.Fatalf("expected expensive-node to beat unstable cheap-node")
	}
}

func TestLoadPricingConfigFromDiskMtimeCache(t *testing.T) {
	tmpHome := t.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpHome)
	ResetPricingCache()
	defer func() {
		ResetPricingCache()
		C.SetHomeDir(oldHome)
	}()

	// Missing file -> defaults
	cfg0 := loadPricingConfig()
	if !cfg0.Enabled || cfg0.Sensitivity != PricingSensitivityBalanced {
		t.Fatalf("unexpected default config: %+v", cfg0)
	}

	// Write valid proxy-pricing.json
	path := filepath.Join(tmpHome, pricingFileName)
	raw1 := `{"v":1,"enabled":true,"sensitivity":"aggressive","subscriptionTiers":{"s1":"cheap"},"nodeSources":{"n1":"s1"},"nodeMultipliers":{"n2":3.0}}`
	if err := os.WriteFile(path, []byte(raw1), 0o644); err != nil {
		t.Fatal(err)
	}
	cfg1 := loadPricingConfig()
	if cfg1.Sensitivity != PricingSensitivityAggressive {
		t.Fatalf("got sensitivity %s, want aggressive", cfg1.Sensitivity)
	}
	if got := cfg1.ResolveCostFactor("n1"); math.Abs(got-0.5) > 1e-9 {
		t.Fatalf("n1 cost=%v, want 0.5", got)
	}
	if got := cfg1.ResolveCostFactor("n2"); math.Abs(got-3.0) > 1e-9 {
		t.Fatalf("n2 cost=%v, want 3.0", got)
	}
}
