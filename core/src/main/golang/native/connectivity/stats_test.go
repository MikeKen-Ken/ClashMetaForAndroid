package connectivity

import (
	"encoding/json"
	"os"
	"reflect"
	"strconv"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

func TestDecayWeightHalvesEveryHalfLife(t *testing.T) {
	if DecayWeight(0) != 1 {
		t.Fatalf("today weight = %v, want 1", DecayWeight(0))
	}
	if diff := DecayWeight(3) - 0.25; diff < -1e-9 || diff > 1e-9 {
		t.Fatalf("3-day weight = %v, want 0.25", DecayWeight(3))
	}
	if DecayWeight(30) != 0 {
		t.Fatalf("30-day weight = %v, want 0", DecayWeight(30))
	}
}

func TestFailurePenaltyRaisesAvgDelay(t *testing.T) {
	prior := 400.0
	nowSec := time.Now().Unix()
	mostlyFast := penalizedDelayScore(WeightedStats{
		Success:  10,
		Failure:  0,
		DelaySum: 10 * 200,
	}, prior, nowSec)
	withFailure := penalizedDelayScore(WeightedStats{
		Success:  10,
		Failure:  1,
		DelaySum: 10*200 + 5000,
	}, prior, nowSec)
	if mostlyFast <= withFailure {
		t.Fatalf("mostlyFast=%v should beat withFailure=%v", mostlyFast, withFailure)
	}
}

func TestSmoothedAvgUsesPriorForSmallSample(t *testing.T) {
	avg := smoothedEffectiveAvgDelay(WeightedStats{
		Success:  1,
		Failure:  0,
		DelaySum: 100,
	}, 400, time.Now().Unix())
	if avg <= 100 || avg >= 400 {
		t.Fatalf("smoothed avg=%v, want between 100 and 400", avg)
	}
}

func TestSortNamesByConnectivityOrder(t *testing.T) {
	ctx := ScoreContext{
		byProxy: map[string]WeightedStats{
			"node-low": {
				Success:  2,
				Failure:  8,
				DelaySum: 2*200 + 8*5000,
			},
			"node-high": {
				Success:  45,
				Failure:  2,
				DelaySum: 45*200 + 2*5000,
			},
		},
		priorDelayMs: 400,
	}
	if ctx.ScoreFor("node-high") <= ctx.ScoreFor("node-low") {
		t.Fatal("node-high should beat node-low")
	}
	if ctx.ScoreFor("node-untested") <= ctx.ScoreFor("node-low") {
		t.Fatal("untested should beat clearly bad node")
	}
}

func TestRecordFailureAddsPenaltyDelay(t *testing.T) {
	statsMu.Lock()
	statsCache = make(map[string]proxyConnectivityEntry)
	statsLoaded = true
	statsMu.Unlock()

	RecordDelayTestResult("test-node", 0, 5000)

	statsMu.Lock()
	entry := statsCache["test-node"]
	statsMu.Unlock()
	if entry.Days == nil {
		t.Fatal("expected day entry")
	}
	var found dayCounts
	for _, counts := range entry.Days {
		found = counts
		break
	}
	if found.Failure != 1 || found.DelaySum != 5000 {
		t.Fatalf("counts=%+v, want f=1 ds=5000", found)
	}
	if entry.LastSuccessAt != 0 {
		t.Fatalf("failure should not set lastSuccessAt, got %d", entry.LastSuccessAt)
	}

	ClearAll()
}

func TestRecordSuccessSetsLastSuccessAt(t *testing.T) {
	statsMu.Lock()
	statsCache = make(map[string]proxyConnectivityEntry)
	statsLoaded = true
	statsMu.Unlock()
	defer ClearAll()

	before := time.Now().Unix()
	RecordDelayTestResult("ok-node", 180, 5000)
	after := time.Now().Unix()

	statsMu.Lock()
	entry := statsCache["ok-node"]
	statsMu.Unlock()
	if entry.LastSuccessAt < before || entry.LastSuccessAt > after {
		t.Fatalf("lastSuccessAt=%d, want in [%d,%d]", entry.LastSuccessAt, before, after)
	}

	RecordDelayTestResult("ok-node", 0, 5000)
	statsMu.Lock()
	afterFail := statsCache["ok-node"].LastSuccessAt
	statsMu.Unlock()
	if afterFail != entry.LastSuccessAt {
		t.Fatalf("failure should not change lastSuccessAt: got %d want %d", afterFail, entry.LastSuccessAt)
	}
}

func TestSumStatsTakesMaxLastSuccessAt(t *testing.T) {
	day := todayKey(time.Now())
	left := map[string]proxyConnectivityEntry{
		"node": {
			Days:          map[string]dayCounts{day: {Success: 1, DelaySum: 100}},
			LastSuccessAt: 100,
		},
	}
	right := map[string]proxyConnectivityEntry{
		"node": {
			Days:          map[string]dayCounts{day: {Success: 1, DelaySum: 200}},
			LastSuccessAt: 250,
		},
	}
	merged := sumStats(left, right)
	if merged["node"].LastSuccessAt != 250 {
		t.Fatalf("lastSuccessAt=%d want 250", merged["node"].LastSuccessAt)
	}
}

func TestSubtractCopiesLastSuccessAt(t *testing.T) {
	day := todayKey(time.Now())
	current := map[string]proxyConnectivityEntry{
		"node": {
			Days:          map[string]dayCounts{day: {Success: 8, DelaySum: 800}},
			LastSuccessAt: 500,
		},
	}
	imported := map[string]proxyConnectivityEntry{
		"node": {
			Days:          map[string]dayCounts{day: {Success: 5, DelaySum: 500}},
			LastSuccessAt: 400,
		},
	}
	own := subtractStats(current, imported)
	if own["node"].LastSuccessAt != 500 {
		t.Fatalf("own lastSuccessAt=%d want 500", own["node"].LastSuccessAt)
	}
}

func TestOlderDayCountsLessThanToday(t *testing.T) {
	today := time.Date(2026, 7, 5, 12, 0, 0, 0, time.Local)
	days := map[string]dayCounts{
		"2026-07-05": {Success: 10, Failure: 0, DelaySum: 3000},
		"2026-07-02": {Success: 10, Failure: 0, DelaySum: 3000},
	}
	weighted := sumWeightedDays(days, today)
	if weighted.Success <= 10 || weighted.Success >= 20 {
		t.Fatalf("weighted success=%v, want between 10 and 20", weighted.Success)
	}
}

func syncTestData(success, failure int64) map[string]proxyConnectivityEntry {
	day := todayKey(time.Now())
	return map[string]proxyConnectivityEntry{
		"node": {
			Days: map[string]dayCounts{
				day: {
					Success:  success,
					Failure:  failure,
					DelaySum: success*200 + failure*5000,
				},
			},
		},
	}
}

func syncTestCounts(data map[string]proxyConnectivityEntry) dayCounts {
	return data["node"].Days[todayKey(time.Now())]
}

func TestSyncMergeUsesFreshLocalContribution(t *testing.T) {
	current := syncTestData(8, 3)
	remoteOthers := syncTestData(5, 1)
	own := subtractStats(current, remoteOthers)
	merged := sumStats(own, remoteOthers)

	if counts := syncTestCounts(own); counts.Success != 3 || counts.Failure != 2 {
		t.Fatalf("own=%+v, want s=3 f=2", counts)
	}
	if counts := syncTestCounts(merged); counts.Success != 8 || counts.Failure != 3 {
		t.Fatalf("merged=%+v, want s=8 f=3", counts)
	}
}

func TestSyncRetryUsesPersistedBaselineIdempotently(t *testing.T) {
	current := syncTestData(8, 3)
	persistedBaseline := syncTestData(5, 1)
	own := subtractStats(current, persistedBaseline)
	merged := sumStats(own, persistedBaseline)

	if counts := syncTestCounts(merged); counts.Success != 8 || counts.Failure != 3 {
		t.Fatalf("retry merged=%+v, want s=8 f=3", counts)
	}
}

func TestSyncMergePreservesCountersRecordedDuringWebDav(t *testing.T) {
	latestCurrent := syncTestData(9, 3)
	persistedBaseline := syncTestData(5, 1)
	own := subtractStats(latestCurrent, persistedBaseline)
	merged := sumStats(own, persistedBaseline)

	if counts := syncTestCounts(own); counts.Success != 4 || counts.Failure != 2 {
		t.Fatalf("own=%+v, want s=4 f=2", counts)
	}
	if counts := syncTestCounts(merged); counts.Success != 9 || counts.Failure != 3 {
		t.Fatalf("merged=%+v, want s=9 f=3", counts)
	}
}

func TestNewerClearAllDropsLocalHistory(t *testing.T) {
	ClearAll()
	t.Cleanup(ClearAll)

	statsMu.Lock()
	statsCache = syncTestData(8, 1)
	statsLoaded = true
	statsMu.Unlock()

	raw := MergeRaw(
		`{"v":2,"data":{}}`,
		`{"v":2,"data":{}}`,
		`{"v":2,"resets":{},"clearAll":{"counter":1,"deviceId":"device-a"}}`,
	)
	var result statsSyncMergeResult
	if err := json.Unmarshal([]byte(raw), &result); err != nil {
		t.Fatal(err)
	}
	if !result.OK {
		t.Fatalf("merge failed: %s", result.Error)
	}
	if len(result.Merged) != 0 || result.ClearAll.Counter != 1 || result.ClearAll.DeviceID != "device-a" {
		t.Fatalf("result=%+v, want an empty aggregate at clear-all generation 1", result)
	}

	day := todayKey(time.Now())
	remote := `{"v":2,"data":{"fresh":{"days":{"` + day + `":{"s":2}}}}}`
	raw = MergeRaw(
		`{"v":2,"data":{}}`,
		remote,
		`{"v":2,"resets":{},"clearAll":{"counter":1,"deviceId":"device-a"}}`,
	)
	if err := json.Unmarshal([]byte(raw), &result); err != nil {
		t.Fatal(err)
	}
	if !result.OK {
		t.Fatalf("post-clear merge failed: %s", result.Error)
	}
	if _, restored := result.Merged["node"]; restored {
		t.Fatal("clear-all should not restore the wiped node")
	}
	if result.Merged["fresh"].Days[day].Success != 2 {
		t.Fatalf("fresh=%+v, want the post-clear sample", result.Merged["fresh"])
	}
}

func TestNewerResetRemovesOldAggregateAndBaseline(t *testing.T) {
	current := syncTestData(300, 0)
	baseline := syncTestData(200, 0)
	active := map[string]resetGeneration{
		"node": {Counter: 1, DeviceID: "device-b"},
	}

	removeAdvancedResetData(current, baseline, nil, active)

	if _, found := current["node"]; found {
		t.Fatal("new reset should remove the old aggregate")
	}
	if _, found := baseline["node"]; found {
		t.Fatal("new reset should remove the old imported baseline")
	}
}

func TestKnownResetPreservesPostResetMeasurements(t *testing.T) {
	current := syncTestData(3, 0)
	baseline := map[string]proxyConnectivityEntry{}
	known := map[string]resetGeneration{
		"node": {Counter: 1, DeviceID: "device-b"},
	}

	removeAdvancedResetData(current, baseline, known, known)

	if counts := syncTestCounts(current); counts.Success != 3 {
		t.Fatalf("post-reset success=%d, want 3", counts.Success)
	}
}

func TestConcurrentResetOrderingUsesDeviceIDAsTieBreaker(t *testing.T) {
	left := map[string]resetGeneration{
		"node": {Counter: 4, DeviceID: "device-a"},
	}
	right := map[string]resetGeneration{
		"node": {Counter: 4, DeviceID: "device-b"},
	}

	merged, err := mergeResetWatermarks(left, right)
	if err != nil {
		t.Fatal(err)
	}
	if merged["node"].DeviceID != "device-b" {
		t.Fatalf("winner=%+v, want device-b", merged["node"])
	}
}

func TestResetWatermarksKeepOnlyLatestGenerationPerNode(t *testing.T) {
	older := map[string]resetGeneration{
		"node": {Counter: 2, DeviceID: "device-z"},
	}
	newer := map[string]resetGeneration{
		"node": {Counter: 3, DeviceID: "device-a"},
	}

	merged, err := mergeResetWatermarks(older, newer)
	if err != nil {
		t.Fatal(err)
	}
	if len(merged) != 1 || merged["node"].Counter != 3 {
		t.Fatalf("merged=%+v, want one generation at counter 3", merged)
	}
}

func TestResetWatermarkUnionRejectsMoreThanLimit(t *testing.T) {
	left := make(map[string]resetGeneration, maxResetEntries)
	right := make(map[string]resetGeneration, maxResetEntries)
	for index := 0; index < maxResetEntries; index++ {
		left["left-"+strconv.Itoa(index)] = resetGeneration{Counter: 1, DeviceID: "device-a"}
		right["right-"+strconv.Itoa(index)] = resetGeneration{Counter: 1, DeviceID: "device-b"}
	}

	if _, err := mergeResetWatermarks(left, right); err == nil {
		t.Fatal("oversized reset watermark union should be rejected")
	}
}

func TestClearProxyRemovesOnlyTarget(t *testing.T) {
	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"keep": {Days: map[string]dayCounts{"2026-07-22": {Success: 1, DelaySum: 100}}},
		"drop": {Days: map[string]dayCounts{"2026-07-22": {Success: 2, DelaySum: 200}}},
	}
	statsLoaded = true
	statsMu.Unlock()

	ClearProxy("drop")

	statsMu.Lock()
	_, dropOk := statsCache["drop"]
	_, keepOk := statsCache["keep"]
	statsMu.Unlock()
	if dropOk {
		t.Fatal("drop should be removed")
	}
	if !keepOk {
		t.Fatal("keep should remain")
	}
	ClearAll()
}

func TestPruneExpiredEntriesRemovesEmptyProxyKeys(t *testing.T) {
	now := time.Now()
	expiredDay := now.AddDate(0, 0, -(retentionDays + 1)).Format("2006-01-02")
	freshDay := todayKey(now)

	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"stale": {Days: map[string]dayCounts{expiredDay: {Success: 1, DelaySum: 100}}},
		"keep":  {Days: map[string]dayCounts{freshDay: {Success: 2, DelaySum: 200}}},
		"empty": {Days: map[string]dayCounts{}},
	}
	statsLoaded = true
	changed := pruneExpiredEntries(now)
	_, staleOk := statsCache["stale"]
	_, keepOk := statsCache["keep"]
	_, emptyOk := statsCache["empty"]
	statsMu.Unlock()
	defer ClearAll()

	if !changed {
		t.Fatal("expected prune to report changes")
	}
	if staleOk || emptyOk {
		t.Fatalf("stale/empty should be removed: stale=%v empty=%v", staleOk, emptyOk)
	}
	if !keepOk {
		t.Fatal("keep should remain")
	}

}

func TestQueryScoreRowsOrder(t *testing.T) {
	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"low": {
			Days: map[string]dayCounts{
				todayKey(time.Now()): {Success: 2, Failure: 8, DelaySum: 2*200 + 8*5000},
			},
		},
		"high": {
			Days: map[string]dayCounts{
				todayKey(time.Now()): {Success: 45, Failure: 2, DelaySum: 45*200 + 2*5000},
			},
			LastSuccessAt: 1_725_000_000,
		},
	}
	statsLoaded = true
	statsMu.Unlock()

	rows := QueryScoreRows([]string{"low", "high", "none"})
	if len(rows) != 3 {
		t.Fatalf("len=%d", len(rows))
	}
	if rows[0].Name != "high" {
		t.Fatalf("first=%s want high", rows[0].Name)
	}
	if rows[0].LastSuccessAt != 1_725_000_000 {
		t.Fatalf("high lastSuccessAt=%d want 1725000000", rows[0].LastSuccessAt)
	}
	var none *ScoreRow
	for i := range rows {
		if rows[i].Name == "none" {
			none = &rows[i]
			break
		}
	}
	if none == nil || none.HasStats || none.LastSuccessAt != 0 {
		t.Fatalf("none=%+v want no stats", none)
	}
	ClearAll()
}

func TestShouldApplyConnectivityOrder(t *testing.T) {
	if shouldApplyConnectivityOrder(map[string]any{"type": "select"}) {
		t.Fatal("select should not apply connectivity order")
	}
	if shouldApplyConnectivityOrder(map[string]any{"type": "Selector"}) {
		t.Fatal("Selector should not apply connectivity order")
	}
	if !shouldApplyConnectivityOrder(map[string]any{"type": "url-test"}) {
		t.Fatal("url-test should apply connectivity order")
	}
	if !shouldApplyConnectivityOrder(map[string]any{"type": "fallback"}) {
		t.Fatal("fallback should apply connectivity order")
	}
	if shouldApplyConnectivityOrder(nil) {
		t.Fatal("nil should not apply connectivity order")
	}
}

func TestSortGroupProxiesFieldSkipsSelector(t *testing.T) {
	group := map[string]any{
		"type":    "select",
		"proxies": []any{"DIRECT", "Auto", "JP"},
	}
	sortGroupProxiesField(group)
	list := group["proxies"].([]any)
	if list[0] != "DIRECT" || list[1] != "Auto" || list[2] != "JP" {
		t.Fatalf("select proxies reordered: %v", list)
	}
}

func TestDayAgeInDaysAcrossDST(t *testing.T) {
	loc, err := time.LoadLocation("America/New_York")
	if err != nil {
		loc = time.FixedZone("DST-23", -4*3600)
	}
	// 2026-03-08 is US spring-forward (23-hour day in America/New_York).
	today := time.Date(2026, 3, 9, 12, 0, 0, 0, loc)
	if age := dayAgeInDays("2026-03-08", today); age != 1 {
		t.Fatalf("DST yesterday age=%d, want 1", age)
	}
	if age := dayAgeInDays("2026-03-10", today); age != -1 {
		t.Fatalf("tomorrow age=%d, want -1", age)
	}
	if DecayWeight(-1) != 1 {
		t.Fatalf("tomorrow weight=%v, want 1", DecayWeight(-1))
	}
	if DecayWeight(-2) != 0 {
		t.Fatalf("2-day future weight=%v, want 0", DecayWeight(-2))
	}
}

func TestPruneStatsDataTimezoneTolerance(t *testing.T) {
	now := time.Now()
	tomorrow := now.AddDate(0, 0, 1).Format("2006-01-02")
	twoDaysFuture := now.AddDate(0, 0, 2).Format("2006-01-02")
	data := map[string]proxyConnectivityEntry{
		"node": {
			Days: map[string]dayCounts{
				tomorrow:      {Success: 3, DelaySum: 300},
				twoDaysFuture: {Success: 5, DelaySum: 500},
			},
		},
	}
	pruned := pruneStatsData(data, now)
	if pruned["node"].Days[tomorrow].Success != 3 {
		t.Fatalf("expected tomorrow entry kept, got %+v", pruned["node"].Days)
	}
	if _, exists := pruned["node"].Days[twoDaysFuture]; exists {
		t.Fatalf("expected +2 day entry pruned, got %+v", pruned["node"].Days)
	}
}

func TestMergeRawBlocksStaleNodeAfterLocalReset(t *testing.T) {
	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{}
	statsLastOthers = map[string]proxyConnectivityEntry{}
	statsHasBaseline = true
	statsResets = map[string]resetGeneration{
		"node-a": {Counter: 3, DeviceID: "android-1"},
	}
	statsClearAll = resetGeneration{}
	statsLoaded = true
	statsMu.Unlock()
	defer ClearAll()

	today := todayKey(time.Now())
	remoteOthers, _ := json.Marshal(statsFileV2{
		V: 2,
		Data: map[string]proxyConnectivityEntry{
			"node-a": {Days: map[string]dayCounts{today: {Success: 50, DelaySum: 5000}}},
			"node-b": {Days: map[string]dayCounts{today: {Success: 10, DelaySum: 1000}}},
		},
	})
	previousOthers, _ := json.Marshal(statsFileV2{V: 2, Data: map[string]proxyConnectivityEntry{}})
	incomingWatermarks, _ := json.Marshal(resetWatermarksPayload{
		V:      2,
		Resets: map[string]resetGeneration{"node-a": {Counter: 2, DeviceID: "android-1"}},
	})

	raw := MergeRaw(string(previousOthers), string(remoteOthers), string(incomingWatermarks))
	var res statsSyncMergeResult
	if err := json.Unmarshal([]byte(raw), &res); err != nil || !res.OK {
		t.Fatalf("MergeRaw failed: err=%v raw=%s", err, raw)
	}
	if _, exists := res.Merged["node-a"]; exists {
		t.Fatalf("node-a should stay cleared when local reset generation is newer: %+v", res.Merged["node-a"])
	}
	if res.Merged["node-b"].Days[today].Success != 10 {
		t.Fatalf("node-b should still merge, got %+v", res.Merged["node-b"])
	}
}

func TestJitterPenaltyPrefersSteadyOverJitteryNode(t *testing.T) {
	prior := 400.0
	nowSec := time.Now().Unix()
	steady := penalizedDelayScore(WeightedStats{
		Success:          10,
		DelaySum:         2200,
		JitterCount:      10,
		JitterDelaySum:   2200,
		JitterDelaySqSum: 10 * 220 * 220,
	}, prior, nowSec)
	jittery := penalizedDelayScore(WeightedStats{
		Success:          10,
		DelaySum:         2200,
		JitterCount:      10,
		JitterDelaySum:   2200,
		JitterDelaySqSum: 5*80*80 + 5*360*360,
	}, prior, nowSec)
	if steady <= jittery {
		t.Fatalf("steady (%v) should outrank jittery (%v) at identical mean delay", steady, jittery)
	}
}

func TestRecentConsecutiveFailureDemotesAndDecaysAndClears(t *testing.T) {
	prior := 300.0
	nowSec := int64(1_800_000_000)
	healthy := WeightedStats{Success: 50, DelaySum: 50 * 150}
	justFailed := WeightedStats{
		Success:             50,
		Failure:             2,
		DelaySum:            50*150 + 2*5000,
		LastSuccessAt:       nowSec - 600,
		LastFailureAt:       nowSec,
		ConsecutiveFailures: 2,
	}
	fourHoursLater := justFailed
	recovered := justFailed
	recovered.LastSuccessAt = nowSec + 10

	avgHealthy := smoothedEffectiveAvgDelay(healthy, prior, nowSec)
	avgFailedNow := smoothedEffectiveAvgDelay(justFailed, prior, nowSec)
	avgFailedLater := smoothedEffectiveAvgDelay(fourHoursLater, prior, nowSec+4*3600)
	avgRecovered := smoothedEffectiveAvgDelay(recovered, prior, nowSec+20)

	if avgFailedNow <= avgHealthy+1000 {
		t.Fatalf("recent failure should strongly demote node: now=%v healthy=%v", avgFailedNow, avgHealthy)
	}
	if avgFailedLater >= avgFailedNow {
		t.Fatalf("recent failure penalty should decay over time: later=%v now=%v", avgFailedLater, avgFailedNow)
	}
	if avgRecovered >= avgFailedNow {
		t.Fatalf("recovery (ls > lf) should clear recent failure penalty: recovered=%v failed=%v", avgRecovered, avgFailedNow)
	}
}

func TestMedianPriorIgnoresDeadNodesAndClamps(t *testing.T) {
	byProxy := map[string]WeightedStats{
		"dead-1": {Failure: 50, DelaySum: 50 * 5000},
		"dead-2": {Failure: 50, DelaySum: 50 * 5000},
		"fast-1": {Success: 10, DelaySum: 10 * 80},
		"fast-2": {Success: 10, DelaySum: 10 * 90},
		"mid-1":  {Success: 10, DelaySum: 10 * 220},
	}
	prior := computePriorEffectiveDelayMsFromProxies(byProxy)
	if prior != 150.0 {
		t.Fatalf("expected median(80, 90, 220)=90 clamped to 150.0, got %v", prior)
	}
	high := map[string]WeightedStats{
		"slow-1": {Success: 10, DelaySum: 10 * 900},
		"slow-2": {Success: 10, DelaySum: 10 * 1200},
	}
	if got := computePriorEffectiveDelayMsFromProxies(high); got != 600.0 {
		t.Fatalf("expected upper clamp 600.0, got %v", got)
	}
}

func TestSumAndSubtractPreserveJitterAndClearCfOnNewerSuccess(t *testing.T) {
	day := todayKey(time.Now())
	devA := map[string]proxyConnectivityEntry{
		"node": {
			Days:                map[string]dayCounts{day: {Success: 1, Failure: 2, DelaySum: 10100, JitterSuccess: 1, JitterDelaySum: 100, JitterDelaySqSum: 10000}},
			LastSuccessAt:       100,
			LastFailureAt:       200,
			ConsecutiveFailures: 2,
		},
	}
	devB := map[string]proxyConnectivityEntry{
		"node": {
			Days:                map[string]dayCounts{day: {Success: 2, DelaySum: 400, JitterSuccess: 2, JitterDelaySum: 400, JitterDelaySqSum: 80000}},
			LastSuccessAt:       300,
			LastFailureAt:       150,
			ConsecutiveFailures: 0,
		},
	}
	merged := sumStats(devA, devB)
	got := merged["node"]
	if got.ConsecutiveFailures != 0 || got.LastSuccessAt != 300 || got.LastFailureAt != 200 {
		t.Fatalf("expected cf cleared because ls=300 > lf=200, got %+v", got)
	}
	if got.Days[day].JitterSuccess != 3 || got.Days[day].JitterDelaySum != 500 || got.Days[day].JitterDelaySqSum != 90000 {
		t.Fatalf("expected additive jitter fields, got %+v", got.Days[day])
	}
	own := subtractStats(merged, devA)
	if own["node"].Days[day].JitterSuccess != 2 || own["node"].Days[day].JitterDelaySqSum != 80000 {
		t.Fatalf("expected subtract to preserve jitter deltas, got %+v", own["node"].Days[day])
	}
}

func TestDifferentiatedThroughputScoringByGroupProfile(t *testing.T) {
	nowSec := int64(1_800_000_000)
	ctx := ScoreContext{
		byProxy: map[string]WeightedStats{
			"low-rtt-mid-pipe": {
				Success:             20,
				DelaySum:            20 * 60,
				ThroughputKbps:      10_000, // 10 MB/s
				ThroughputSamples:   5,
				ThroughputUpdatedAt: nowSec,
			},
			"high-rtt-big-pipe": {
				Success:             20,
				DelaySum:            20 * 170,
				ThroughputKbps:      35_000, // 35 MB/s
				ThroughputSamples:   5,
				ThroughputUpdatedAt: nowSec,
			},
			"low-rtt-throttled": {
				Success:             20,
				DelaySum:            20 * 60,
				ThroughputKbps:      300, // 300 KB/s
				ThroughputSamples:   5,
				ThroughputUpdatedAt: nowSec,
			},
			"unstable-big-pipe": {
				Success:             20,
				Failure:             3,
				DelaySum:            20*60 + 3*5000,
				LastSuccessAt:       nowSec - 600,
				LastFailureAt:       nowSec,
				ConsecutiveFailures: 3,
				ThroughputKbps:      50_000,
				ThroughputSamples:   5,
				ThroughputUpdatedAt: nowSec,
			},
		},
		priorDelayMs: 200,
		nowSec:       nowSec,
	}

	// Auto / Default: low-RTT 60ms (10MB/s) beats high-RTT 170ms (35MB/s); throttled 300KB/s gets demoted.
	if ctx.ScoreForGroup("low-rtt-mid-pipe", "Auto") <= ctx.ScoreForGroup("high-rtt-big-pipe", "Auto") {
		t.Fatal("Auto should prefer low-RTT 60ms over high-RTT 170ms even when 170ms has higher throughput")
	}
	if ctx.ScoreForGroup("low-rtt-mid-pipe", "Auto") <= ctx.ScoreForGroup("low-rtt-throttled", "Auto") {
		t.Fatal("Auto should demote severely throttled 300KB/s node")
	}

	// Google: throttled 300KB/s loses to smooth 170ms high-throughput pipe.
	if ctx.ScoreForGroup("high-rtt-big-pipe", "Google") <= ctx.ScoreForGroup("low-rtt-throttled", "Google") {
		t.Fatal("Google should demote severely throttled node below capable node")
	}

	// Download-Auto: 35MB/s big pipe beats 10MB/s pipe, and stability still overrides a repeatedly failing pipe.
	if ctx.ScoreForGroup("high-rtt-big-pipe", "Download-Auto") <= ctx.ScoreForGroup("low-rtt-throttled", "Download-Auto") {
		t.Fatal("Download-Auto should strongly prefer big pipe over throttled node")
	}
	if ctx.ScoreForGroup("high-rtt-big-pipe", "Download-Auto") <= ctx.ScoreForGroup("unstable-big-pipe", "Download-Auto") {
		t.Fatal("Download-Auto must still keep unstable failing node behind healthy big pipe")
	}
	// Unobserved throughput stays neutral (delta = 0).
	if d := computeThroughputDeltaMs(WeightedStats{Success: 10}, ScoreProfileDownload, nowSec); d != 0 {
		t.Fatalf("unobserved throughput delta = %v, want 0", d)
	}
}

func TestPassiveThroughputEWMAAndSyncMerge(t *testing.T) {
	ClearAll()
	t.Cleanup(ClearAll)
	now := time.Now()
	today := todayKey(now)
	persistStatsRecordBatch([]statsRecordSample{
		{name: "pipe", delay: 80, timeout: 5000, at: now},
		{name: "pipe", throughputKbps: 10_000, at: now.Add(time.Second)},
		{name: "pipe", throughputKbps: 1_000, at: now.Add(2 * time.Second)},
		{name: "pipe", throughputKbps: 20_000, at: now.Add(3 * time.Second)},
	})
	entry := statsCache["pipe"]
	if entry.ThroughputKbps != 13015 || entry.ThroughputSamples != 3 || entry.Days[today].Success != 1 {
		t.Fatalf("unexpected EWMA entry: %+v", entry)
	}

	devOlder := map[string]proxyConnectivityEntry{
		"pipe": {
			Days:                map[string]dayCounts{today: {Success: 1, DelaySum: 80}},
			ThroughputKbps:      2000,
			ThroughputSamples:   4,
			ThroughputUpdatedAt: now.Unix() - 100,
		},
	}
	devNewer := map[string]proxyConnectivityEntry{
		"pipe": {
			Days:                map[string]dayCounts{today: {Success: 1, DelaySum: 80}},
			ThroughputKbps:      25000,
			ThroughputSamples:   2,
			ThroughputUpdatedAt: now.Unix(),
		},
	}
	merged := sumStats(devOlder, devNewer)
	if merged["pipe"].ThroughputKbps != 25000 || merged["pipe"].ThroughputSamples != 2 {
		t.Fatalf("expected newest tpt to win in sumStats, got %+v", merged["pipe"])
	}
}

func TestDisplayedEffectiveDelayMsForGroupMatchesSortOrder(t *testing.T) {
	nowSec := int64(1_800_000_000)
	ctx := ScoreContext{
		byProxy: map[string]WeightedStats{
			"big-pipe": {
				Success:             20,
				DelaySum:            20 * 170,
				ThroughputKbps:      35_000,
				ThroughputSamples:   5,
				ThroughputUpdatedAt: nowSec,
			},
			"throttled": {
				Success:             20,
				DelaySum:            20 * 60,
				ThroughputKbps:      300,
				ThroughputSamples:   5,
				ThroughputUpdatedAt: nowSec,
			},
		},
		priorDelayMs: 200,
		nowSec:       nowSec,
	}

	dlBig := ctx.DisplayedEffectiveDelayMsForGroup("big-pipe", "Download-Auto")
	dlThrottled := ctx.DisplayedEffectiveDelayMsForGroup("throttled", "Download-Auto")
	if dlBig >= dlThrottled {
		t.Fatalf("Download-Auto card numbers must agree with sort order: big=%d throttled=%d", dlBig, dlThrottled)
	}
	if ctx.DisplayedEffectiveDelayMsForGroup("big-pipe", "Auto") == dlBig {
		t.Fatal("Auto and Download-Auto displayed delays should differ for high-throughput pipe")
	}
}

func TestPruneAndDecodeSanitizeMetadataAndRejectNegativeCounters(t *testing.T) {
	now := time.Now()
	freshDay := todayKey(now)
	staleTpt := now.Add(-31 * 24 * time.Hour).Unix()

	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"node": {
			Days:                map[string]dayCounts{freshDay: {Success: 3, DelaySum: 300}},
			LastSuccessAt:       500,
			LastFailureAt:       400,
			ConsecutiveFailures: 2,
			ThroughputKbps:      20_000,
			ThroughputSamples:   5,
			ThroughputUpdatedAt: staleTpt,
		},
	}
	statsLoaded = true
	changed := pruneExpiredEntries(now)
	entry := statsCache["node"]
	statsMu.Unlock()
	defer ClearAll()

	if !changed {
		t.Fatal("expected pruneExpiredEntries to report metadata cleanup")
	}
	if entry.ConsecutiveFailures != 0 {
		t.Fatalf("expected cf=0 when ls>lf, got %d", entry.ConsecutiveFailures)
	}
	if entry.ThroughputKbps != 0 || entry.ThroughputSamples != 0 || entry.ThroughputUpdatedAt != 0 {
		t.Fatalf("expected stale throughput cleared, got %+v", entry)
	}

	if ReplaceRaw(`{"v":2,"data":{"bad":{"days":{"` + freshDay + `":{"s":1}},"cf":-1}}}`) {
		t.Fatal("ReplaceRaw must reject negative cf")
	}
	if _, err := decodeStatsData(`{"v":2,"data":{"bad":{"days":{"` + freshDay + `":{"s":1}},"tp":-100}}}`); err == nil {
		t.Fatal("decodeStatsData must reject negative tp")
	}
}

func TestThroughputOnlySurvivalClearProxyMultiKeyAndSubtractNoPeerEcho(t *testing.T) {
	now := time.Now()
	freshDay := todayKey(now)
	nowUnix := now.Unix()

	// 1) Throughput-only entry (Days == nil) must survive pruneExpiredEntries and persistStatsRecordBatch
	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"tp-only": {
			ThroughputKbps:      25_000,
			ThroughputSamples:   2,
			ThroughputUpdatedAt: nowUnix - 10,
		},
	}
	statsLoaded = true
	pruneExpiredEntries(now)
	if _, ok := statsCache["tp-only"]; !ok {
		statsMu.Unlock()
		t.Fatal("expected throughput-only entry to survive pruneExpiredEntries")
	}
	statsMu.Unlock()
	ctx := BuildScoreContext()
	if ctx.DisplayedEffectiveDelayMs("tp-only") != -1 {
		t.Fatalf("expected untested throughput-only card delay -1, got %d", ctx.DisplayedEffectiveDelayMs("tp-only"))
	}
	if ctx.ScoreForGroup("tp-only", "Download-Auto") <= ctx.ScoreForGroup("unseen-node", "Download-Auto") {
		t.Fatal("expected Download-Auto score to reflect passive throughput on throughput-only node")
	}

	// 2) subtractStats must not echo peer metadata when current equals baseline timestamps
	peerOnly := map[string]proxyConnectivityEntry{
		"shared": {
			Days:                map[string]dayCounts{freshDay: {Success: 2, DelaySum: 200}},
			LastSuccessAt:       nowUnix - 50,
			LastFailureAt:       nowUnix - 20,
			ConsecutiveFailures: 2,
			ThroughputKbps:      10_000,
			ThroughputSamples:   3,
			ThroughputUpdatedAt: nowUnix - 30,
		},
	}
	current := map[string]proxyConnectivityEntry{
		"shared": {
			Days:                map[string]dayCounts{freshDay: {Success: 3, DelaySum: 280}},
			LastSuccessAt:       nowUnix - 50,
			LastFailureAt:       nowUnix - 20,
			ConsecutiveFailures: 2,
			ThroughputKbps:      10_000,
			ThroughputSamples:   3,
			ThroughputUpdatedAt: nowUnix - 30,
		},
	}
	own := subtractStats(current, peerOnly)
	if own["shared"].ThroughputKbps != 0 || own["shared"].LastFailureAt != 0 || own["shared"].LastSuccessAt != 0 {
		t.Fatalf("expected subtractStats not to echo unchanged peer metadata, got %+v", own["shared"])
	}

	// 3) ClearProxyWithResets with multi-key incomingResets must purge all advanced reset proxies
	tmpHome := t.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpHome)
	defer C.SetHomeDir(oldHome)

	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"a": {Days: map[string]dayCounts{freshDay: {Success: 1, DelaySum: 100}}},
		"b": {Days: map[string]dayCounts{freshDay: {Success: 1, DelaySum: 100}}},
	}
	statsResets = map[string]resetGeneration{}
	statsLastOthers = map[string]proxyConnectivityEntry{}
	statsHasBaseline = true
	statsLoaded = true
	statsMu.Unlock()

	ok := ClearProxyWithResets("a", `{"v":2,"resets":{"a":{"counter":1,"deviceId":"dev1"},"b":{"counter":1,"deviceId":"dev1"}}}`)
	if !ok {
		t.Fatal("ClearProxyWithResets failed")
	}
	statsMu.Lock()
	_, hasB := statsCache["b"]
	statsMu.Unlock()
	if hasB {
		t.Fatal("expected ClearProxyWithResets to also remove proxy b whose reset watermark advanced")
	}
}

func TestAsyncBatchBufferingAndExplicitFlush(t *testing.T) {
	tmpHome := t.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpHome)
	defer C.SetHomeDir(oldHome)

	ClearAll()
	t.Cleanup(ClearAll)

	now := time.Now()
	persistStatsRecordBatchWithMode([]statsRecordSample{
		{name: "async-pipe", throughputKbps: 12_000, at: now},
	}, false)

	statsMu.Lock()
	entry := statsCache["async-pipe"]
	dirty := statsDirty
	passiveDirty := statsPassiveDirty
	statsMu.Unlock()
	if entry.ThroughputKbps != 12_000 || dirty || !passiveDirty {
		t.Fatalf("expected passive-only dirty throughput sample in memory, got entry=%+v dirty=%v passiveDirty=%v", entry, dirty, passiveDirty)
	}
	if _, err := os.Stat(statsFilePath()); !os.IsNotExist(err) {
		t.Fatalf("async-only batch must not flush to disk immediately, stat err=%v", err)
	}

	Flush()

	statsMu.Lock()
	dirtyAfterFlush := statsDirty
	passiveDirtyAfterFlush := statsPassiveDirty
	statsLoaded = false
	statsCache = nil
	statsMu.Unlock()
	if dirtyAfterFlush || passiveDirtyAfterFlush {
		t.Fatalf("expected dirty flags false after Flush, got dirty=%v passiveDirty=%v", dirtyAfterFlush, passiveDirtyAfterFlush)
	}

	raw, err := os.ReadFile(statsFilePath())
	if err != nil || len(raw) == 0 {
		t.Fatalf("expected persisted stats file after Flush, err=%v", err)
	}

	// Verify reload from disk preserves the flushed sample and RecordPassiveThroughput + Flush works end-to-end.
	ctx := BuildScoreContext()
	if ctx.byProxy["async-pipe"].ThroughputKbps != 12_000 {
		t.Fatalf("reloaded async-pipe throughput=%d, want 12000", ctx.byProxy["async-pipe"].ThroughputKbps)
	}

	RecordPassiveThroughput("e2e-async", 18_000)
	Flush()

	statsMu.Lock()
	statsLoaded = false
	statsCache = nil
	statsMu.Unlock()

	ctx2 := BuildScoreContext()
	if ctx2.byProxy["e2e-async"].ThroughputKbps != 18_000 {
		t.Fatalf("expected e2e-async persisted after Flush, got %d", ctx2.byProxy["e2e-async"].ThroughputKbps)
	}
}

func TestRunStatsRecordBatchesWithFlushDebouncesAsyncAndCancelsOnSync(t *testing.T) {
	requests := make(chan statsRecordRequest, 4)
	var syncPersistCount, asyncPersistCount, flushDirtyCount int
	flushed := make(chan struct{}, 2)

	done := make(chan struct{})
	go func() {
		defer close(done)
		runStatsRecordBatchesWithFlush(
			requests,
			func(samples []statsRecordSample, syncPersist bool) {
				if syncPersist {
					syncPersistCount++
				} else {
					asyncPersistCount++
				}
			},
			func() {
				flushDirtyCount++
				flushed <- struct{}{}
			},
			20*time.Millisecond,
		)
	}()

	requests <- statsRecordRequest{
		sample: statsRecordSample{name: "p", throughputKbps: 1000, at: time.Now()},
	}
	select {
	case <-flushed:
	case <-time.After(time.Second):
		t.Fatal("expected debounced async flush timer to fire")
	}

	syncDone := make(chan struct{})
	requests <- statsRecordRequest{
		sample: statsRecordSample{name: "p", delay: 50, timeout: 5000, at: time.Now()},
		done:   syncDone,
	}
	<-syncDone
	close(requests)
	<-done

	if asyncPersistCount != 1 || syncPersistCount != 1 || flushDirtyCount != 1 {
		t.Fatalf("unexpected counts async=%d sync=%d flushDirty=%d", asyncPersistCount, syncPersistCount, flushDirtyCount)
	}
}

func TestRunStatsRecordBatchesSeparatesPassiveFlushDelayAndPreservesScoreCache(t *testing.T) {
	requests := make(chan statsRecordRequest, 4)
	flushed := make(chan time.Time, 2)

	done := make(chan struct{})
	go func() {
		defer close(done)
		runStatsRecordBatchesWithFlushDelays(
			requests,
			func([]statsRecordSample, bool) {},
			func() { flushed <- time.Now() },
			20*time.Millisecond,
			120*time.Millisecond,
		)
	}()

	start := time.Now()
	requests <- statsRecordRequest{
		sample: statsRecordSample{name: "tp", throughputKbps: 2048, at: start},
	}
	select {
	case <-flushed:
		t.Fatal("passive throughput sample flushed at active delay instead of passive delay")
	case <-time.After(60 * time.Millisecond):
	}
	select {
	case <-flushed:
	case <-time.After(time.Second):
		t.Fatal("expected passive flush timer to fire")
	}

	requests <- statsRecordRequest{
		sample: statsRecordSample{name: "probe", delay: 40, timeout: 5000, at: time.Now()},
	}
	select {
	case <-flushed:
	case <-time.After(80 * time.Millisecond):
		t.Fatal("expected active async probe flush timer to fire promptly")
	}
	close(requests)
	<-done

	tmpHome := t.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpHome)
	defer C.SetHomeDir(oldHome)
	ClearAll()
	t.Cleanup(ClearAll)

	persistStatsRecordBatchWithMode([]statsRecordSample{
		{name: "cached-node", delay: 50, timeout: 5000, at: time.Now()},
	}, false)
	_ = BuildScoreContext()

	statsMu.Lock()
	seqBefore := statsMutationSeq
	cachedBefore := cachedByProxy
	statsMu.Unlock()
	if cachedBefore == nil {
		t.Fatal("expected cachedByProxy to be populated")
	}

	flushDirtyConnectivityStats()

	statsMu.Lock()
	seqAfter := statsMutationSeq
	cachedAfter := cachedByProxy
	dirtyAfter := statsDirty
	passiveDirtyAfter := statsPassiveDirty
	statsMu.Unlock()
	if seqAfter != seqBefore {
		t.Fatalf("flushDirtyConnectivityStats bumped statsMutationSeq from %d to %d", seqBefore, seqAfter)
	}
	if cachedAfter == nil {
		t.Fatal("flushDirtyConnectivityStats wiped cachedByProxy")
	}
	if dirtyAfter || passiveDirtyAfter {
		t.Fatalf("expected dirty flags cleared after flush, got dirty=%v passiveDirty=%v", dirtyAfter, passiveDirtyAfter)
	}
}

func TestMergeRawAcrossDayBoundaries(t *testing.T) {
	tmpHome := t.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpHome)
	defer C.SetHomeDir(oldHome)

	ClearAll()
	t.Cleanup(ClearAll)

	now := time.Now()
	today := todayKey(now)
	yesterday := now.AddDate(0, 0, -1).Format("2006-01-02")
	oldestKept := cutoffDayKey(now)
	expired := now.AddDate(0, 0, -retentionDays).Format("2006-01-02")

	statsMu.Lock()
	statsCache = map[string]proxyConnectivityEntry{
		"node": {
			Days: map[string]dayCounts{
				expired:    {Success: 5, DelaySum: 500},
				oldestKept: {Success: 3, DelaySum: 300},
				yesterday:  {Success: 4, DelaySum: 400},
				today:      {Success: 2, DelaySum: 200},
			},
			LastSuccessAt: now.Unix() - 10,
		},
	}
	statsDirty = true
	statsLoaded = true
	statsMu.Unlock()

	previousOthers, _ := json.Marshal(statsFileV2{
		V: 2,
		Data: map[string]proxyConnectivityEntry{
			"node": {
				Days: map[string]dayCounts{
					oldestKept: {Success: 1, DelaySum: 100},
					yesterday:  {Success: 2, DelaySum: 200},
				},
			},
		},
	})
	remoteOthers, _ := json.Marshal(statsFileV2{
		V: 2,
		Data: map[string]proxyConnectivityEntry{
			"node": {
				Days: map[string]dayCounts{
					expired:    {Success: 9, DelaySum: 900},
					oldestKept: {Success: 2, DelaySum: 200},
					yesterday:  {Success: 5, DelaySum: 500},
					today:      {Success: 1, DelaySum: 100},
				},
			},
		},
	})

	raw := MergeRaw(string(previousOthers), string(remoteOthers), `{"v":2,"resets":{}}`)
	var res statsSyncMergeResult
	if err := json.Unmarshal([]byte(raw), &res); err != nil || !res.OK {
		t.Fatalf("MergeRaw failed: err=%v raw=%s", err, raw)
	}

	got := res.Merged["node"].Days
	if _, hasExpired := got[expired]; hasExpired {
		t.Fatalf("expected expired day %s to be pruned, got %+v", expired, got)
	}
	if got[oldestKept].Success != 4 || got[yesterday].Success != 7 || got[today].Success != 3 {
		t.Fatalf("unexpected day-boundary merge counts: %+v", got)
	}

	statsMu.Lock()
	dirty := statsDirty
	statsMu.Unlock()
	if dirty {
		t.Fatal("expected statsDirty=false after MergeRaw")
	}
}

func TestDailyCapAndRecentFailRatePreventStaleLossyNodeLockIn(t *testing.T) {
	now := time.Now()
	today := todayKey(now)
	yesterday := now.AddDate(0, 0, -1).Format("2006-01-02")
	nowSec := now.Unix()

	lossyDays := map[string]dayCounts{
		yesterday: {Success: 2500, Failure: 50, DelaySum: 2500*700 + 50*5000},
		today:     {Success: 200, Failure: 40, DelaySum: 200*900 + 40*5000},
	}
	cleanDays := map[string]dayCounts{
		yesterday: {Success: 20, Failure: 0, DelaySum: 20 * 400},
		today:     {Success: 14, Failure: 0, DelaySum: 14 * 400},
	}

	lossy := sumWeightedDays(lossyDays, now)
	lossy.LastSuccessAt = nowSec
	lossy.LastFailureAt = nowSec - 10
	lossy.ThroughputKbps = 600
	lossy.ThroughputSamples = 20
	lossy.ThroughputUpdatedAt = nowSec

	clean := sumWeightedDays(cleanDays, now)
	clean.LastSuccessAt = nowSec

	byProxy := map[string]WeightedStats{
		"lossy-heavy": lossy,
		"clean-today": clean,
	}
	ctx := ScoreContext{
		byProxy:      byProxy,
		priorDelayMs: computePriorEffectiveDelayMsFromProxies(byProxy),
		nowSec:       nowSec,
	}
	if ctx.ScoreForGroup("clean-today", "Google") <= ctx.ScoreForGroup("lossy-heavy", "Google") {
		t.Fatalf("clean-today (%v) should outrank lossy-heavy (%v) in Google group",
			ctx.ScoreForGroup("clean-today", "Google"), ctx.ScoreForGroup("lossy-heavy", "Google"))
	}
	if got := computeThroughputDeltaMs(lossy, ScoreProfileGoogle, nowSec); got != 0 {
		t.Fatalf("expected neutral 0ms delta for 600 KiB/s Google video stream, got %v", got)
	}
}

func TestGoogleProfileDemotesThrottledNodeWithOldHistory(t *testing.T) {
	now := time.Now()
	today := todayKey(now)
	fiveDaysAgo := now.AddDate(0, 0, -5).Format("2006-01-02")
	nowSec := now.Unix()

	throttledDays := map[string]dayCounts{
		fiveDaysAgo: {Success: 50, Failure: 0, DelaySum: 50 * 240},
		today:       {Success: 45, Failure: 5, DelaySum: 45*640 + 5*5000},
	}
	cleanDays := map[string]dayCounts{
		fiveDaysAgo: {Success: 50, Failure: 0, DelaySum: 50 * 900},
		today:       {Success: 50, Failure: 0, DelaySum: 50 * 500},
	}
	fastDays := map[string]dayCounts{
		fiveDaysAgo: {Success: 50, Failure: 0, DelaySum: 50 * 750},
		today:       {Success: 46, Failure: 4, DelaySum: 46*680 + 4*5000},
	}

	throttled := sumWeightedDays(throttledDays, now)
	throttled.LastSuccessAt = nowSec
	throttled.ThroughputKbps = 245
	throttled.ThroughputSamples = 200
	throttled.ThroughputUpdatedAt = nowSec

	clean := sumWeightedDays(cleanDays, now)
	clean.LastSuccessAt = nowSec

	fast := sumWeightedDays(fastDays, now)
	fast.LastSuccessAt = nowSec
	fast.ThroughputKbps = 1000
	fast.ThroughputSamples = 50
	fast.ThroughputUpdatedAt = nowSec

	byProxy := map[string]WeightedStats{
		"throttled-old-star": throttled,
		"clean-recent":       clean,
		"fast-1000kbps":      fast,
	}
	ctx := ScoreContext{
		byProxy:      byProxy,
		priorDelayMs: computePriorEffectiveDelayMsFromProxies(byProxy),
		nowSec:       nowSec,
	}
	if ctx.ScoreForGroup("clean-recent", "Google") <= ctx.ScoreForGroup("throttled-old-star", "Google") {
		t.Fatalf("clean-recent (%v) should outrank throttled-old-star (%v) in Google",
			ctx.ScoreForGroup("clean-recent", "Google"), ctx.ScoreForGroup("throttled-old-star", "Google"))
	}
	if ctx.ScoreForGroup("fast-1000kbps", "Google") <= ctx.ScoreForGroup("throttled-old-star", "Google") {
		t.Fatalf("fast-1000kbps (%v) should outrank throttled-old-star (%v) in Google",
			ctx.ScoreForGroup("fast-1000kbps", "Google"), ctx.ScoreForGroup("throttled-old-star", "Google"))
	}
	neutral := WeightedStats{
		Success: 20, DelaySum: 20 * 400, ThroughputKbps: 600, ThroughputSamples: 10, ThroughputUpdatedAt: nowSec,
	}
	if got := computeThroughputDeltaMs(neutral, ScoreProfileGoogle, nowSec); got != 0 {
		t.Fatalf("expected 600 KB/s Google stream to stay neutral (0ms), got %v", got)
	}
}

func TestAutoAndGoogleOutrankThrottledNodeOverFastNodeWithSingleFailure(t *testing.T) {
	now := time.Now()
	today := todayKey(now)
	nowSec := now.Unix()

	slow := sumWeightedDays(map[string]dayCounts{
		today: {Success: 40, Failure: 0, DelaySum: 40 * 450},
	}, now)
	slow.LastSuccessAt = nowSec
	slow.ThroughputKbps = 160
	slow.ThroughputSamples = 20
	slow.ThroughputUpdatedAt = nowSec

	fast := sumWeightedDays(map[string]dayCounts{
		today: {Success: 40, Failure: 0, DelaySum: 40 * 480},
	}, now)
	fast.LastSuccessAt = nowSec - 120
	fast.LastFailureAt = nowSec - 60
	fast.ConsecutiveFailures = 1
	fast.ThroughputKbps = 1500
	fast.ThroughputSamples = 10
	fast.ThroughputUpdatedAt = nowSec

	byProxy := map[string]WeightedStats{
		"slow-160":  slow,
		"fast-1500": fast,
	}
	ctx := ScoreContext{
		byProxy:      byProxy,
		priorDelayMs: computePriorEffectiveDelayMsFromProxies(byProxy),
		nowSec:       nowSec,
	}
	for _, group := range []string{"Auto", "Google"} {
		if ctx.ScoreForGroup("fast-1500", group) <= ctx.ScoreForGroup("slow-160", group) {
			t.Fatalf("expected fast-1500 (%v) > slow-160 (%v) in %s",
				ctx.ScoreForGroup("fast-1500", group), ctx.ScoreForGroup("slow-160", group), group)
		}
	}
}

func TestBuildScoreContextReusesDailyCacheAcrossSecondsAndNormalizesStaleThroughput(t *testing.T) {
	statsMu.Lock()
	prevLoaded := statsLoaded
	prevCache := statsCache
	prevSeq := statsMutationSeq
	prevByProxy := cachedByProxy
	prevMapPtr := cachedWeightedMapPtr
	prevMapLen := cachedWeightedMapLen
	prevCachedSeq := cachedWeightedSeq
	prevDayKey := cachedWeightedDayKey
	prevPrior := cachedPriorDelayMs
	t.Cleanup(func() {
		statsMu.Lock()
		statsLoaded = prevLoaded
		statsCache = prevCache
		statsMutationSeq = prevSeq
		cachedByProxy = prevByProxy
		cachedWeightedMapPtr = prevMapPtr
		cachedWeightedMapLen = prevMapLen
		cachedWeightedSeq = prevCachedSeq
		cachedWeightedDayKey = prevDayKey
		cachedPriorDelayMs = prevPrior
		statsMu.Unlock()
	})

	now := time.Now()
	nowSec := now.Unix()
	today := todayKey(now)
	statsLoaded = true
	statsCache = map[string]proxyConnectivityEntry{
		"node-stale-tp": {
			Days: map[string]dayCounts{
				today: {Success: 2, DelaySum: 200},
			},
			LastSuccessAt:       nowSec + maxFutureTimestampSkew + 120,
			LastFailureAt:       nowSec + maxFutureTimestampSkew + 60,
			ConsecutiveFailures: 5,
			ThroughputKbps:      50000,
			ThroughputSamples:   10,
			ThroughputUpdatedAt: nowSec - throughputRetentionSecs - 1,
		},
	}
	bumpStatsMutationLocked()
	statsMu.Unlock()

	ctx1 := BuildScoreContext()
	ptr1 := reflect.ValueOf(ctx1.byProxy).Pointer()
	ctx2 := BuildScoreContext()
	ptr2 := reflect.ValueOf(ctx2.byProxy).Pointer()
	if ptr1 != ptr2 {
		t.Fatalf("expected cached daily map reused across calls: %x != %x", ptr1, ptr2)
	}
	// Simulate next second without mutating statsCache: daily aggregate map must still be reused.
	ctx3 := ScoreContext{
		byProxy:      ctx1.byProxy,
		priorDelayMs: ctx1.priorDelayMs,
		nowSec:       nowSec + 5,
	}
	norm := normalizeWeightedStatsAt(ctx3.byProxy["node-stale-tp"], ctx3.nowSec)
	if norm.ThroughputKbps != 0 || norm.ThroughputSamples != 0 || norm.ThroughputUpdatedAt != 0 {
		t.Fatalf("expected stale throughput zeroed by normalizeWeightedStatsAt, got %+v", norm)
	}
	if norm.LastSuccessAt != ctx3.nowSec || norm.LastFailureAt != ctx3.nowSec {
		t.Fatalf("expected future timestamps clamped to nowSec=%d, got ls=%d lf=%d", ctx3.nowSec, norm.LastSuccessAt, norm.LastFailureAt)
	}
}
