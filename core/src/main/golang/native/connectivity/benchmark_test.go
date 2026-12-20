package connectivity

import (
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

func setupBenchmarkConnectivity1000(b *testing.B) ([]string, func()) {
	b.Helper()
	tmpDir := b.TempDir()
	oldHome := C.Path.HomeDir()
	C.SetHomeDir(tmpDir)
	ResetPricingCache()

	now := time.Now()
	statsMu.Lock()
	statsCache = make(map[string]proxyConnectivityEntry, 1000)
	statsLastOthers = nil
	statsHasBaseline = false
	statsResets = make(map[string]resetGeneration)
	statsClearAll = resetGeneration{}
	statsDirty = false
	statsPassiveDirty = false
	statsLoaded = true
	lastPrunedDay = todayKey(now)

	names := make([]string, 1000)
	marks := []string{"✅ 专线", "VIP Pro", "高速节点", "标准线路", "旗舰IPLC", "备用"}
	for i := 0; i < 1000; i++ {
		name := fmt.Sprintf("🇯🇵 %s 节点-%04d", marks[i%len(marks)], i)
		names[i] = name
		days := make(map[string]dayCounts, 20)
		for d := 0; d < 20; d++ {
			dayKey := now.AddDate(0, 0, -d).Format("2006-01-02")
			delay := int64(80 + (i*17+d*13)%450)
			days[dayKey] = dayCounts{
				Success:          12,
				Failure:          int64(d % 3),
				DelaySum:         delay * 12,
				JitterSuccess:    12,
				JitterDelaySum:   delay * 12,
				JitterDelaySqSum: (delay*delay + 400) * 12,
			}
		}
		statsCache[name] = proxyConnectivityEntry{
			Days:                days,
			LastSuccessAt:       now.Unix() - int64(i%300),
			LastFailureAt:       now.Unix() - int64(600+i%1800),
			ConsecutiveFailures: int64(i % 2),
			ThroughputKbps:      int64(2048 + (i*131)%40000),
			ThroughputSamples:   8,
			ThroughputUpdatedAt: now.Unix() - int64(i%3600),
		}
	}
	bumpStatsMutationLocked()
	statsMu.Unlock()

	pricingJSON := `{
		"v": 1,
		"enabled": true,
		"sensitivity": "balanced",
		"subscriptionTiers": {"sub_fast": "expensive", "sub_cheap": "cheap"},
		"subscriptionNameTiers": {
			"✅ 专线": "cheap",
			"VIP Pro": "expensive",
			"旗舰IPLC": "expensive",
			"备用": "cheap"
		}
	}`
	_ = os.WriteFile(filepath.Join(tmpDir, pricingFileName), []byte(pricingJSON), 0o644)

	cleanup := func() {
		ResetPricingCache()
		ClearAll()
		C.SetHomeDir(oldHome)
	}
	return names, cleanup
}

func BenchmarkBuildScoreContext1000(b *testing.B) {
	_, cleanup := setupBenchmarkConnectivity1000(b)
	defer cleanup()

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		ctx := BuildScoreContext()
		if ctx.priorDelayMs <= 0 {
			b.Fatal("invalid prior")
		}
	}
}

func BenchmarkQueryCardAndSort1000(b *testing.B) {
	names, cleanup := setupBenchmarkConnectivity1000(b)
	defer cleanup()
	ctx := BuildScoreContext()

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		sum := 0
		for _, name := range names {
			sum += ctx.DisplayedEffectiveDelayMsForGroup(name, "Google")
			sum += ctx.DisplayedScoreForGroup(name, "Google")
		}
		sorted := SortNamesWithContext(ctx, names, "Google")
		if len(sorted) != len(names) || sum == 0 {
			b.Fatal("unexpected result")
		}
	}
}

func BenchmarkScoreSingleNodeWithNameTiers(b *testing.B) {
	names, cleanup := setupBenchmarkConnectivity1000(b)
	defer cleanup()
	ctx := BuildScoreContext()
	target := names[7]

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if ctx.ScoreForGroup(target, "Download-Auto") <= 0 {
			b.Fatal("invalid score")
		}
	}
}
