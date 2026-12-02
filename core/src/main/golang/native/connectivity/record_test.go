package connectivity

import (
	"os"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

// Recording/reset tests must never touch the user's core home.
func TestMain(m *testing.M) {
	dir, err := os.MkdirTemp("", "connectivity-tests-")
	if err != nil {
		panic(err)
	}
	C.SetHomeDir(dir)
	code := m.Run()
	_ = os.RemoveAll(dir)
	os.Exit(code)
}

func TestRecordingCountsBothOutcomesDuringBurst(t *testing.T) {
	ClearAll()
	t.Cleanup(ClearAll)
	for i := 0; i < 10; i++ {
		RecordDelayTestResult("mixed", 200, 5000)
		RecordDelayTestResult("mixed", 0, 5000)
	}
	counts := statsCache["mixed"].Days[todayKey(time.Now())]
	if counts.Success != 10 || counts.Failure != 10 || counts.DelaySum != 52000 {
		t.Fatalf("burst must preserve the 50%% success rate: %+v", counts)
	}
	// Raw pooled counters retain every remote sample as well.
	merged := sumStats(statsCache, map[string]proxyConnectivityEntry{
		"mixed": {Days: map[string]dayCounts{todayKey(time.Now()): {Success: 100, DelaySum: 10000}}},
	})
	counts = merged["mixed"].Days[todayKey(time.Now())]
	if counts.Success != 110 || counts.Failure != 10 {
		t.Fatalf("lost shared samples: %+v", counts)
	}
}

func TestRecordingPenaltyFollowsUnifiedBaseline(t *testing.T) {
	ClearAll()
	t.Cleanup(ClearAll)
	RecordDelayTestResult("short", 0, 1000)
	RecordDelayTestResult("long", 0, 10000)
	today := todayKey(time.Now())
	if got := statsCache["short"].Days[today].DelaySum; got != defaultPenaltyDelayMs {
		t.Fatalf("short deadline penalty = %d; want %d", got, defaultPenaltyDelayMs)
	}
	if got := statsCache["long"].Days[today].DelaySum; got != defaultPenaltyDelayMs {
		t.Fatalf("long deadline penalty = %d; want %d", got, defaultPenaltyDelayMs)
	}
	RecordDelayTestResult("unset", 0, 0)
	if got := statsCache["unset"].Days[today].DelaySum; got != defaultPenaltyDelayMs {
		t.Fatalf("unset deadline penalty = %d; want %d", got, defaultPenaltyDelayMs)
	}
	RecordDelayTestResult("boundary", 1000, 1000)
	if counts := statsCache["boundary"].Days[todayKey(time.Now())]; counts.Failure != 1 || counts.DelaySum != defaultPenaltyDelayMs {
		t.Fatalf("deadline boundary must fail with unified penalty: %+v", counts)
	}
	if entry := statsCache["short"]; entry.ConsecutiveFailures != 1 || entry.LastFailureAt <= 0 {
		t.Fatalf("expected cf=1 and lf>0 after failure, got %+v", entry)
	}
	RecordDelayTestResult("short", 150, 1500)
	if entry := statsCache["short"]; entry.ConsecutiveFailures != 0 || entry.LastSuccessAt < entry.LastFailureAt {
		t.Fatalf("expected cf reset to 0 after success, got %+v", entry)
	}
}

func TestSkippedObservationsDoNotChangeStats(t *testing.T) {
	ClearAll()
	t.Cleanup(ClearAll)
	RecordDelayTestResult("node", -1, 5000)
	RecordDelayTestResult("node", -2, 5000)
	if len(statsCache) != 0 {
		t.Fatal("skipped tests became observations")
	}
}

func TestDisplayedEffectiveDelayRequiresOwnSamples(t *testing.T) {
	ClearAll()
	t.Cleanup(ClearAll)
	if got := BuildScoreContext().DisplayedEffectiveDelayMs("missing"); got != -1 {
		t.Fatalf("missing node = %d; want -1", got)
	}
	RecordDelayTestResult("node", 180, 5000)
	if got := BuildScoreContext().DisplayedEffectiveDelayMs("node"); got <= 0 {
		t.Fatalf("node with samples = %d; want a positive delay", got)
	}
}
