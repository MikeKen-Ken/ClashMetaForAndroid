package connectivity

import (
	"encoding/json"
	"strconv"
	"testing"
	"time"
)

func TestDecayWeightHalvesEveryHalfLife(t *testing.T) {
	if DecayWeight(0) != 1 {
		t.Fatalf("today weight = %v, want 1", DecayWeight(0))
	}
	if diff := DecayWeight(3) - 0.5; diff < -1e-9 || diff > 1e-9 {
		t.Fatalf("3-day weight = %v, want 0.5", DecayWeight(3))
	}
	if DecayWeight(30) != 0 {
		t.Fatalf("30-day weight = %v, want 0", DecayWeight(30))
	}
}

func TestFailurePenaltyRaisesAvgDelay(t *testing.T) {
	prior := 400.0
	mostlyFast := penalizedDelayScore(WeightedStats{
		Success:  10,
		Failure:  0,
		DelaySum: 10 * 200,
	}, prior)
	withFailure := penalizedDelayScore(WeightedStats{
		Success:  10,
		Failure:  1,
		DelaySum: 10*200 + 5000,
	}, prior)
	if mostlyFast <= withFailure {
		t.Fatalf("mostlyFast=%v should beat withFailure=%v", mostlyFast, withFailure)
	}
}

func TestSmoothedAvgUsesPriorForSmallSample(t *testing.T) {
	avg := smoothedEffectiveAvgDelay(WeightedStats{
		Success:  1,
		Failure:  0,
		DelaySum: 100,
	}, 400)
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
