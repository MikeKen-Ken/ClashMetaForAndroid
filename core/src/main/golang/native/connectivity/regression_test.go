package connectivity

import (
	"encoding/json"
	"math"
	"strconv"
	"testing"
	"time"

	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
)

func TestNodeSourcesNormalDoesNotCrossMatchSubstringTier(t *testing.T) {
	raw := rawPricingConfig{
		V:           1,
		Sensitivity: "balanced",
		SubscriptionTiers: map[string]string{
			"sub_cat_exp": "expensive",
		},
		SubscriptionNameTiers: map[string]string{
			"猫":  "expensive",
			"黑猫": "normal",
		},
		NodeSources: map[string]string{
			"🇯🇵 黑猫 01": "sub_blackcat_normal",
			"🇯🇵 猫 01":  "sub_cat_exp",
		},
	}
	cfg := sanitizePricingConfig(raw)

	// Node bound in NodeSources to a normal subscription must NOT fall back to "猫" substring.
	if got := cfg.ResolveCostFactor("🇯🇵 黑猫 01"); math.Abs(got-1.0) > 1e-9 {
		t.Fatalf("normal subscription node got cross-matched costFactor=%v, want 1.0", got)
	}
	if got := cfg.ResolveCostFactor("🇯🇵 猫 01"); math.Abs(got-2.5) > 1e-9 {
		t.Fatalf("expensive subscription node costFactor=%v, want 2.5", got)
	}
	// Standalone node without NodeSources disambiguates via explicit longer "黑猫": "normal".
	if got := cfg.ResolveCostFactor("🇺🇸 黑猫 Standalone 02"); math.Abs(got-1.0) > 1e-9 {
		t.Fatalf("standalone longer normal mark costFactor=%v, want 1.0", got)
	}
}

func TestLocalThroughputAndSuccessSurvivePeerClockSkewOnMerge(t *testing.T) {
	tmpHome := t.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpHome)
	defer C.SetHomeDir(oldHome)

	ClearAll()
	t.Cleanup(ClearAll)

	now := time.Now()
	day := todayKey(now)
	peerAheadTs := now.Unix() + 45 // Peer clock 45s ahead (within 300s skew allowance)

	// Step 1: Merge remote snapshot from peer with ahead clock.
	remote1, _ := json.Marshal(statsFileV2{
		V: 2,
		Data: map[string]proxyConnectivityEntry{
			"fast-node": {
				Days:                map[string]dayCounts{day: {Success: 2, DelaySum: 200}},
				LastSuccessAt:       peerAheadTs,
				ThroughputKbps:      1500,
				ThroughputSamples:   2,
				ThroughputUpdatedAt: peerAheadTs,
			},
		},
	})
	res1Raw := MergeRaw(`{"v":2,"data":{}}`, string(remote1), `{"v":2,"resets":{}}`)
	var res1 statsSyncMergeResult
	if err := json.Unmarshal([]byte(res1Raw), &res1); err != nil || !res1.OK {
		t.Fatalf("initial merge failed: %v %s", err, res1Raw)
	}

	// Step 2: Record local high-throughput observation & fresh delay test on this device.
	RecordPassiveThroughput("fast-node", 100_000)
	RecordDelayTestResult("fast-node", 40, 5000)
	Flush()

	// Step 3: Next merge with unchanged peer snapshot must preserve local throughput update!
	res2Raw := MergeRaw(string(remote1), string(remote1), `{"v":2,"resets":{}}`)
	var res2 statsSyncMergeResult
	if err := json.Unmarshal([]byte(res2Raw), &res2); err != nil || !res2.OK {
		t.Fatalf("second merge failed: %v %s", err, res2Raw)
	}
	if res2.Own["fast-node"].ThroughputKbps <= 1500 {
		t.Fatalf("local throughput was wiped by peer clock skew! own=%+v", res2.Own["fast-node"])
	}
	if res2.Merged["fast-node"].ThroughputKbps <= 1500 {
		t.Fatalf("merged throughput lost local measurement: %+v", res2.Merged["fast-node"])
	}
}

func TestApplyProxyOrderPinsNestedGroupAtTailOfDownloadAuto(t *testing.T) {
	ClearAll()
	t.Cleanup(ClearAll)

	now := time.Now()
	day := todayKey(now)
	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"dl-throttled": {
			Days:                map[string]dayCounts{day: {Success: 5, Failure: 3, DelaySum: 17500}},
			LastFailureAt:       now.Unix() - 30,
			ConsecutiveFailures: 2,
			ThroughputKbps:      200, // Heavy penalty on Download profile
			ThroughputSamples:   6,
			ThroughputUpdatedAt: now.Unix(),
		},
		"dl-fast": {
			Days:                map[string]dayCounts{day: {Success: 10, DelaySum: 900}},
			LastSuccessAt:       now.Unix(),
			ThroughputKbps:      50_000,
			ThroughputSamples:   8,
			ThroughputUpdatedAt: now.Unix(),
		},
	}
	statsMutationSeq++
	statsLoaded = true
	statsMu.Unlock()

	rawCfg := &config.RawConfig{
		ProxyGroup: []map[string]any{
			{
				"name":    "Auto",
				"type":    "fallback",
				"proxies": []any{"dl-throttled", "dl-fast"},
			},
			{
				"name":    "Download-Auto",
				"type":    "fallback",
				"proxies": []any{"dl-throttled", "dl-fast", "Auto"},
			},
		},
	}

	ApplyProxyOrderToRawConfig(rawCfg)

	dlProxies := rawCfg.ProxyGroup[1]["proxies"].([]any)
	if len(dlProxies) != 3 || dlProxies[0] != "dl-fast" || dlProxies[1] != "dl-throttled" || dlProxies[2] != "Auto" {
		t.Fatalf("Download-Auto order corrupted nested Auto fallback position: %v", dlProxies)
	}
}

func TestClearAllWithResetsRecoversFromOversizedResetWatermarks(t *testing.T) {
	tmpHome := t.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpHome)
	defer C.SetHomeDir(oldHome)

	ClearAll()
	t.Cleanup(ClearAll)

	statsMu.Lock()
	oversized := make(map[string]resetGeneration, maxResetEntries+10)
	for i := 0; i < maxResetEntries+10; i++ {
		oversized["stale-node-"+strconv.Itoa(i)] = resetGeneration{Counter: 1, DeviceID: "dev-a"}
	}
	statsResets = oversized
	statsLoaded = true
	statsMu.Unlock()

	ok := ClearAllWithResets(`{"v":2,"resets":{},"clearAll":{"counter":2,"deviceId":"dev-a"}}`)
	if !ok {
		t.Fatal("ClearAllWithResets should recover even when pre-wipe per-node watermarks exceeded maxResetEntries")
	}
	statsMu.Lock()
	resetsLen := len(statsResets)
	clearCounter := statsClearAll.Counter
	statsMu.Unlock()
	if resetsLen != 0 || clearCounter != 2 {
		t.Fatalf("expected clean post-wipe watermarks, got len=%d clearCounter=%d", resetsLen, clearCounter)
	}
}

func TestDisabledPricingReportsNeutralCostFactorInScoreRows(t *testing.T) {
	ResetPricingCache()
	defer ResetPricingCache()

	SetPricingConfigForTest(&ProxyPricingConfig{
		V:           1,
		Enabled:     false,
		Sensitivity: PricingSensitivityBalanced,
		SubscriptionTiers: map[string]PricingTier{
			"sub_exp": PricingTierExpensive,
		},
		NodeSources: map[string]string{
			"exp-node": "sub_exp",
		},
	})

	rows := QueryScoreRows([]string{"exp-node"})
	if len(rows) != 1 || math.Abs(rows[0].CostFactor-1.0) > 1e-9 {
		t.Fatalf("disabled pricing leaked non-neutral CostFactor in ScoreRow: %+v", rows)
	}
}

func TestStaleInFlightEncodedSnapshotCannotClobberClearAllWithResets(t *testing.T) {
	tmpHome := t.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpHome)
	defer C.SetHomeDir(oldHome)

	ClearAll()
	t.Cleanup(ClearAll)

	day := todayKey(time.Now())
	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"zombie": {Days: map[string]dayCounts{day: {Success: 9, DelaySum: 900}}},
	}
	staleSeq := bumpStatsMutationLocked()
	staleBytes, err := encodeConnectivityStatsData(statsCache, nil, nil, resetGeneration{}, false)
	statsLoaded = true
	statsMu.Unlock()
	if err != nil {
		t.Fatal(err)
	}

	// Simulate ClearAllWithResets completing before the stale in-flight batch hits persistDiskMu.
	if !ClearAllWithResets(`{"v":2,"resets":{},"clearAll":{"counter":3,"deviceId":"dev-wipe"}}`) {
		t.Fatal("ClearAllWithResets failed")
	}
	if err := writeEncodedStatsForSeq(staleBytes, staleSeq); err != nil {
		t.Fatal(err)
	}

	// Reload from disk and verify the wiped state and clearAll=3 survived intact.
	statsMu.Lock()
	statsLoaded = false
	statsCache = nil
	statsMu.Unlock()

	exported := ExportRaw()
	var reloaded statsFileV2
	if err := json.Unmarshal([]byte(exported), &reloaded); err != nil {
		t.Fatal(err)
	}
	if _, resurrected := reloaded.Data["zombie"]; resurrected {
		t.Fatalf("stale in-flight batch resurrected wiped stats on disk: %s", exported)
	}
	statsMu.Lock()
	gotClear := statsClearAll.Counter
	statsMu.Unlock()
	if gotClear != 3 {
		t.Fatalf("clearAll watermark was clobbered, got %d want 3", gotClear)
	}
}
