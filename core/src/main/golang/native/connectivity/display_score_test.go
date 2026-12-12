package connectivity

import (
	"math"
	"testing"
)

func TestDisplayScoreLogScale(t *testing.T) {
	cases := []struct {
		delayMs float64
		want    float64
	}{
		{10, 100.0},
		{50, 100.0},
		{400, 88.25},
		{1000, 71.23},
		{2000, 49.84},
		{5000, 17.07},
		{9000, 4.09},
		{math.NaN(), 88.25},
	}
	for _, c := range cases {
		if got := displayScoreFromAvgDelay(c.delayMs); math.Abs(got-c.want) > 0.1 {
			t.Errorf("displayScoreFromAvgDelay(%v) = %.2f; want %.2f", c.delayMs, got, c.want)
		}
	}
}

func TestScoreRowsSortBeyondDisplayCeiling(t *testing.T) {
	ClearAll()
	t.Cleanup(ClearAll)
	RecordDelayTestResult("dead-few", 100, 5000)
	for i := 0; i < 50; i++ {
		RecordDelayTestResult("dead-few", 0, 5000)
	}
	for i := 0; i < 55; i++ {
		RecordDelayTestResult("dead-all", 0, 5000)
	}
	rows := QueryScoreRows([]string{"dead-all", "dead-few"})
	if rows[0].Name != "dead-few" {
		t.Fatalf("dead-few should rank above dead-all: %+v", rows)
	}
	if rows[0].Score <= rows[1].Score {
		t.Fatalf("dead-few score (%v) should exceed dead-all score (%v)", rows[0].Score, rows[1].Score)
	}
}
