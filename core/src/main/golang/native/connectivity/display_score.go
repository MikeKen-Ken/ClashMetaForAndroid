package connectivity

import "math"

const (
	displayScoreBestDelayMs  = 50.0
	displayScoreScaleDelayMs = 2800.0
)

// displayScoreFromAvgDelay maps effective delay onto 0 to 100 smoothly using
// exponential decay so nodes above 5000ms still retain meaningful separation.
func displayScoreFromAvgDelay(avgDelayMs float64) float64 {
	if math.IsNaN(avgDelayMs) || math.IsInf(avgDelayMs, 0) || avgDelayMs < 0 {
		avgDelayMs = fallbackDelayMs
	}
	if avgDelayMs <= displayScoreBestDelayMs {
		return 100.0
	}
	return 100.0 * math.Exp(-(avgDelayMs-displayScoreBestDelayMs)/displayScoreScaleDelayMs)
}
