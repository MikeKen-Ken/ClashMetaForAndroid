package connectivity

import (
	"encoding/json"
	"errors"
	"math"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"sync"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

const (
	retentionDays                  = 30
	decayHalfLifeDays              = 1.5
	priorVirtualSamples            = 12.0
	fallbackDelayMs                = 400.0
	priorMinDelayMs                = 150.0
	priorMaxDelayMs                = 600.0
	scoreReferenceDelayMs          = 400.0
	defaultPenaltyDelayMs          = 5000
	jitterMaxSampleDelayMs         = 10000
	jitterVirtualSamples           = 5.0
	jitterPenaltyWeight            = 0.5
	jitterMaxStddevMs              = 1000.0
	recentFailureHalfLifeSecs      = 7200.0
	recentFailureMaxAgeSecs        = 86400
	recentFailurePenaltyPerStreak  = 600.0
	recentFailureMaxPenaltyMs       = 3000.0
	maxConsecutiveFailures    int64 = 20
	maxEffectiveDailyTrials         = 50.0
	recentFailRateMinTrials         = 3.0
	recentFailRateVirtualSamples    = 6.0
	recentFailRateWeightMs          = 3000.0
	recentFailRateMaxPenaltyMs      = 2500.0
	throughputMaxKbps         int64 = 500_000
	throughputMaxSamples     int64 = 200
	throughputStaleResetSecs int64 = 2 * 86400
	throughputRetentionSecs  int64 = 30 * 86400
	throughputUpAlpha              = 0.45
	throughputDownAlpha            = 0.30
	maxSafeCount             int64 = 9_007_199_254_740_991
	maxFutureTimestampSkew   int64 = 300
)

type ScoreProfile int

const (
	ScoreProfileDefault ScoreProfile = iota
	ScoreProfileGoogle
	ScoreProfileDownload
)

func containsFoldASCII(s, lowerNeedle string) bool {
	n := len(lowerNeedle)
	if n == 0 {
		return true
	}
	if len(s) < n {
		return false
	}
	first := lowerNeedle[0]
	limit := len(s) - n
	for i := 0; i <= limit; i++ {
		c := s[i]
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		if c != first {
			continue
		}
		matched := true
		for j := 1; j < n; j++ {
			cj := s[i+j]
			if cj >= 'A' && cj <= 'Z' {
				cj += 'a' - 'A'
			}
			if cj != lowerNeedle[j] {
				matched = false
				break
			}
		}
		if matched {
			return true
		}
	}
	return false
}

func ScoreProfileForGroup(groupName string) ScoreProfile {
	if containsFoldASCII(groupName, "download") {
		return ScoreProfileDownload
	}
	if containsFoldASCII(groupName, "google") {
		return ScoreProfileGoogle
	}
	return ScoreProfileDefault
}

type dayCounts struct {
	Success          int64 `json:"s"`
	Failure          int64 `json:"f"`
	DelaySum         int64 `json:"ds,omitempty"`
	JitterSuccess    int64 `json:"js,omitempty"`
	JitterDelaySum   int64 `json:"jd,omitempty"`
	JitterDelaySqSum int64 `json:"jd2,omitempty"`
}

type proxyConnectivityEntry struct {
	Days                map[string]dayCounts `json:"days"`
	LastSuccessAt       int64                `json:"ls,omitempty"`
	LastFailureAt       int64                `json:"lf,omitempty"`
	ConsecutiveFailures int64                `json:"cf,omitempty"`
	ThroughputKbps      int64                `json:"tp,omitempty"`
	ThroughputSamples   int64                `json:"tpn,omitempty"`
	ThroughputUpdatedAt int64                `json:"tpt,omitempty"`
}

type statsFileV2 struct {
	V    int                               `json:"v"`
	Data map[string]proxyConnectivityEntry `json:"data"`
	Sync *statsSyncState                   `json:"_sync,omitempty"`
}

type statsSyncState struct {
	LastOthers      map[string]proxyConnectivityEntry `json:"lastOthers"`
	ResetWatermarks map[string]resetGeneration        `json:"resetWatermarks,omitempty"`
	ClearAll        resetGeneration                   `json:"clearAll,omitempty"`
}

type statsSyncMergeResult struct {
	OK       bool                              `json:"ok"`
	Error    string                            `json:"error,omitempty"`
	Own      map[string]proxyConnectivityEntry `json:"own,omitempty"`
	Merged   map[string]proxyConnectivityEntry `json:"merged,omitempty"`
	Resets   map[string]resetGeneration        `json:"resets,omitempty"`
	ClearAll resetGeneration                   `json:"clearAll,omitempty"`
}

type legacyEntry struct {
	Success int64 `json:"success"`
	Failure int64 `json:"failure"`
}

// WeightedStats 指数衰减加权后的成功/失败/有效延迟/抖动统计（可为小数），以及最近成功/失败状态。
type WeightedStats struct {
	Success             float64
	Failure             float64
	DelaySum            float64
	RecentSuccess       float64
	RecentFailure       float64
	JitterCount         float64
	JitterDelaySum      float64
	JitterDelaySqSum    float64
	LastSuccessAt       int64
	LastFailureAt       int64
	ConsecutiveFailures int64
	ThroughputKbps      int64
	ThroughputSamples   int64
	ThroughputUpdatedAt int64
}

// ScoreContext 批量排序时一次性构建，避免重复扫描统计。
type ScoreContext struct {
	byProxy      map[string]WeightedStats
	priorDelayMs float64
	nowSec       int64
	pricing      ProxyPricingConfig
}

var (
	statsMu          sync.Mutex
	statsCache       map[string]proxyConnectivityEntry
	statsLastOthers  map[string]proxyConnectivityEntry
	statsHasBaseline bool
	statsResets      map[string]resetGeneration
	statsClearAll    resetGeneration
	statsLoaded       bool
	statsDirty        bool
	statsPassiveDirty bool
	lastPrunedDay     string

	statsMutationSeq     uint64
	cachedWeightedMapPtr uintptr
	cachedWeightedMapLen int
	cachedWeightedSeq    uint64
	cachedWeightedDayKey string
	cachedByProxy        map[string]WeightedStats
	cachedPriorDelayMs   float64

	cachedDayWeightKey   string
	cachedDayWeightTable map[string]dayWeightEntry

	persistDiskMu    sync.Mutex
	persistLatestSeq uint64
)

func bumpStatsMutationLocked() uint64 {
	statsMutationSeq++
	cachedByProxy = nil
	cachedWeightedMapPtr = 0
	cachedWeightedMapLen = 0
	return statsMutationSeq
}

func statsFilePath() string {
	return C.Path.Resolve("proxy-connectivity-stats.json")
}

func todayKey(now time.Time) string {
	return now.Format("2006-01-02")
}

func cutoffDayKey(now time.Time) string {
	return now.AddDate(0, 0, -(retentionDays - 1)).Format("2006-01-02")
}

func buildValidDaySet(now time.Time) map[string]struct{} {
	valid := make(map[string]struct{}, retentionDays+1)
	for offset := -(retentionDays - 1); offset <= 1; offset++ {
		valid[now.AddDate(0, 0, offset).Format("2006-01-02")] = struct{}{}
	}
	return valid
}

func sanitizeDayCounts(counts dayCounts) (dayCounts, bool) {
	sanitized := dayCounts{
		Success:          clampSafeCount(counts.Success),
		Failure:          clampSafeCount(counts.Failure),
		DelaySum:         clampSafeCount(counts.DelaySum),
		JitterSuccess:    clampSafeCount(counts.JitterSuccess),
		JitterDelaySum:   clampSafeCount(counts.JitterDelaySum),
		JitterDelaySqSum: clampSafeCount(counts.JitterDelaySqSum),
	}
	nonZero := sanitized.Success > 0 || sanitized.Failure > 0 || sanitized.DelaySum > 0 ||
		sanitized.JitterSuccess > 0 || sanitized.JitterDelaySum > 0 || sanitized.JitterDelaySqSum > 0
	return sanitized, nonZero
}

func pruneDaysWithSet(days map[string]dayCounts, validDays map[string]struct{}) {
	if len(days) == 0 {
		return
	}
	for key, counts := range days {
		if _, ok := validDays[key]; !ok {
			delete(days, key)
			continue
		}
		sanitized, nonZero := sanitizeDayCounts(counts)
		if !nonZero {
			delete(days, key)
			continue
		}
		if sanitized != counts {
			days[key] = sanitized
		}
	}
}

// pruneExpiredEntries 清理各节点过期天键与过期吞吐/失效连续失败；days 与有效吞吐均为空则删除 proxy 条目。
// 调用方须已持有 statsMu。
func pruneExpiredEntries(now time.Time) (changed bool) {
	if statsCache == nil {
		return false
	}
	nowUnix := now.Unix()
	validDays := buildValidDaySet(now)
	for name, entry := range statsCache {
		before := len(entry.Days)
		if entry.Days != nil {
			pruneDaysWithSet(entry.Days, validDays)
			if len(entry.Days) == 0 {
				entry.Days = nil
			}
		}
		tp, tpn, tpt := sanitizeThroughput(entry.ThroughputKbps, entry.ThroughputSamples, entry.ThroughputUpdatedAt, nowUnix)
		if len(entry.Days) == 0 && tp <= 0 {
			delete(statsCache, name)
			changed = true
			continue
		}
		ls := lastSuccessAtOfWithNow(entry, nowUnix)
		lf := lastFailureAtOfWithNow(entry, nowUnix)
		cf := consecutiveFailuresOf(entry, ls, lf)
		metaChanged := ls != entry.LastSuccessAt ||
			lf != entry.LastFailureAt ||
			cf != entry.ConsecutiveFailures ||
			tp != entry.ThroughputKbps ||
			tpn != entry.ThroughputSamples ||
			tpt != entry.ThroughputUpdatedAt
		if len(entry.Days) != before || metaChanged {
			entry.LastSuccessAt = ls
			entry.LastFailureAt = lf
			entry.ConsecutiveFailures = cf
			entry.ThroughputKbps = tp
			entry.ThroughputSamples = tpn
			entry.ThroughputUpdatedAt = tpt
			statsCache[name] = entry
			changed = true
		}
	}
	if changed {
		bumpStatsMutationLocked()
	}
	return changed
}

func dayAgeInDays(dayKey string, today time.Time) int {
	parsed, err := time.ParseInLocation("2006-01-02", dayKey, time.UTC)
	if err != nil {
		return math.MaxInt32
	}
	todayUTC := time.Date(today.Year(), today.Month(), today.Day(), 0, 0, 0, 0, time.UTC)
	dayUTC := time.Date(parsed.Year(), parsed.Month(), parsed.Day(), 0, 0, 0, 0, time.UTC)
	return int(todayUTC.Sub(dayUTC) / (24 * time.Hour))
}

func DecayWeight(ageDays int) float64 {
	if ageDays < -1 || ageDays >= retentionDays {
		return 0
	}
	if ageDays <= 0 {
		return 1
	}
	if decayHalfLifeDays <= 0 {
		return 0
	}
	return math.Pow(0.5, float64(ageDays)/decayHalfLifeDays)
}

type dayWeightEntry struct {
	decay  float64
	recent float64
}

func buildDayWeightTable(today time.Time) map[string]dayWeightEntry {
	table := make(map[string]dayWeightEntry, retentionDays+1)
	for offset := -1; offset < retentionDays; offset++ {
		key := today.AddDate(0, 0, -offset).Format("2006-01-02")
		recent := 0.0
		if offset <= 0 {
			recent = 1.0
		} else if offset == 1 {
			recent = 0.5
		}
		table[key] = dayWeightEntry{decay: DecayWeight(offset), recent: recent}
	}
	return table
}

func sumWeightedDaysWithTable(days map[string]dayCounts, dayWeights map[string]dayWeightEntry) WeightedStats {
	var stats WeightedStats
	for day, counts := range days {
		wEntry := dayWeights[day]
		weight := wEntry.decay
		if weight <= 0 {
			continue
		}
		s := float64(clampSafeCount(counts.Success))
		f := float64(clampSafeCount(counts.Failure))
		ds := float64(clampSafeCount(counts.DelaySum))
		trials := s + f
		scale := 1.0
		if trials > maxEffectiveDailyTrials {
			scale = maxEffectiveDailyTrials / trials
		}
		effWeight := scale * weight
		stats.Success += s * effWeight
		stats.Failure += f * effWeight
		stats.DelaySum += ds * effWeight
		if wEntry.recent > 0 {
			stats.RecentSuccess += s * scale * wEntry.recent
			stats.RecentFailure += f * scale * wEntry.recent
		}
		if counts.JitterSuccess > 0 && counts.JitterDelaySqSum > 0 {
			js := float64(clampSafeCount(counts.JitterSuccess))
			jd := float64(clampSafeCount(counts.JitterDelaySum))
			jd2 := float64(clampSafeCount(counts.JitterDelaySqSum))
			stats.JitterCount += js * effWeight
			stats.JitterDelaySum += jd * effWeight
			stats.JitterDelaySqSum += jd2 * effWeight
		}
	}
	return stats
}

func sumWeightedDays(days map[string]dayCounts, today time.Time) WeightedStats {
	return sumWeightedDaysWithTable(days, buildDayWeightTable(today))
}

func weightedTrialCount(stats WeightedStats) float64 {
	return stats.Success + stats.Failure
}

func dayWeightTableForToday(today time.Time, dayKey string) map[string]dayWeightEntry {
	if dayKey != "" && dayKey == cachedDayWeightKey && cachedDayWeightTable != nil {
		return cachedDayWeightTable
	}
	table := buildDayWeightTable(today)
	if dayKey != "" {
		cachedDayWeightKey = dayKey
		cachedDayWeightTable = table
	}
	return table
}

func collectWeightedStatsFromCache(
	cache map[string]proxyConnectivityEntry,
	today time.Time,
) (WeightedStats, map[string]WeightedStats) {
	global := WeightedStats{}
	byProxy := make(map[string]WeightedStats, len(cache))
	nowUnix := today.Unix()
	dayWeights := buildDayWeightTable(today)
	for name, entry := range cache {
		weighted := sumWeightedDaysWithTable(entry.Days, dayWeights)
		tp, tpn, tpt := sanitizeThroughput(entry.ThroughputKbps, entry.ThroughputSamples, entry.ThroughputUpdatedAt, nowUnix)
		hasDays := weighted.Success > 0 || weighted.Failure > 0
		if !hasDays && tp <= 0 {
			continue
		}
		ls := lastSuccessAtOfWithNow(entry, nowUnix)
		lf := lastFailureAtOfWithNow(entry, nowUnix)
		cf := consecutiveFailuresOf(entry, ls, lf)
		weighted.LastSuccessAt = ls
		weighted.LastFailureAt = lf
		weighted.ConsecutiveFailures = cf
		weighted.ThroughputKbps = tp
		weighted.ThroughputSamples = tpn
		weighted.ThroughputUpdatedAt = tpt
		byProxy[name] = weighted
		global.Success += weighted.Success
		global.Failure += weighted.Failure
		global.DelaySum += weighted.DelaySum
	}
	return global, byProxy
}

func computePriorEffectiveDelayMsFromProxies(byProxy map[string]WeightedStats) float64 {
	if len(byProxy) == 0 {
		return fallbackDelayMs
	}
	avgs := make([]float64, 0, len(byProxy))
	for _, entry := range byProxy {
		if entry.Success <= 0 {
			continue
		}
		trials := weightedTrialCount(entry)
		if trials <= 0 {
			continue
		}
		avg := entry.DelaySum / trials
		if math.IsNaN(avg) || math.IsInf(avg, 0) || avg < 0 {
			continue
		}
		avgs = append(avgs, avg)
	}
	if len(avgs) == 0 {
		return fallbackDelayMs
	}
	sort.Float64s(avgs)
	mid := len(avgs) / 2
	median := avgs[mid]
	if len(avgs)%2 == 0 {
		median = (avgs[mid-1] + avgs[mid]) / 2.0
	}
	if median < priorMinDelayMs {
		return priorMinDelayMs
	}
	if median > priorMaxDelayMs {
		return priorMaxDelayMs
	}
	return median
}

func computeJitterPenaltyMs(stats WeightedStats) float64 {
	if stats.JitterCount < 2.0 || stats.JitterDelaySqSum <= 0 {
		return 0
	}
	mean := stats.JitterDelaySum / stats.JitterCount
	variance := stats.JitterDelaySqSum/stats.JitterCount - mean*mean
	if variance < 0 {
		variance = 0
	}
	stddev := math.Sqrt(variance)
	if math.IsNaN(stddev) || math.IsInf(stddev, 0) {
		return 0
	}
	if stddev > jitterMaxStddevMs {
		stddev = jitterMaxStddevMs
	}
	confidence := stats.JitterCount / (stats.JitterCount + jitterVirtualSamples)
	return jitterPenaltyWeight * stddev * confidence
}

func computeRecentFailurePenaltyMs(stats WeightedStats, nowSec int64) float64 {
	if stats.ConsecutiveFailures <= 0 || stats.LastFailureAt <= 0 || stats.LastSuccessAt > stats.LastFailureAt {
		return 0
	}
	ageSec := nowSec - stats.LastFailureAt
	if ageSec < 0 {
		ageSec = 0
	}
	if ageSec >= recentFailureMaxAgeSecs {
		return 0
	}
	penalty := float64(stats.ConsecutiveFailures) * recentFailurePenaltyPerStreak * math.Pow(0.5, float64(ageSec)/recentFailureHalfLifeSecs)
	if penalty > recentFailureMaxPenaltyMs {
		return recentFailureMaxPenaltyMs
	}
	return penalty
}

func computeRecentFailRatePenaltyMs(stats WeightedStats) float64 {
	recentTotal := stats.RecentSuccess + stats.RecentFailure
	if recentTotal < recentFailRateMinTrials || stats.RecentFailure <= 0 {
		return 0
	}
	failRate := stats.RecentFailure / recentTotal
	conf := recentTotal / (recentTotal + recentFailRateVirtualSamples)
	return math.Min(recentFailRateMaxPenaltyMs, failRate*recentFailRateWeightMs*conf)
}

func computeThroughputDeltaMs(stats WeightedStats, profile ScoreProfile, nowSec int64) float64 {
	if stats.ThroughputKbps <= 0 || stats.ThroughputSamples <= 0 || stats.ThroughputUpdatedAt <= 0 {
		return 0
	}
	ageSec := nowSec - stats.ThroughputUpdatedAt
	if ageSec < 0 {
		ageSec = 0
	}
	if ageSec >= throughputRetentionSecs {
		return 0
	}
	freshness := math.Pow(0.5, float64(ageSec)/float64(throughputStaleResetSecs))
	sampleConf := float64(stats.ThroughputSamples) / (float64(stats.ThroughputSamples) + 2.0)
	w := freshness * sampleConf
	tp := float64(stats.ThroughputKbps)

	switch profile {
	case ScoreProfileDownload:
		if tp < 1024.0 {
			return 900.0 * ((1024.0 - tp) / 1024.0) * w
		}
		if tp >= 4096.0 {
			gain := math.Min(1.0, math.Log2(tp/4096.0)/3.5)
			return -260.0 * gain * w
		}
		return 0
	case ScoreProfileGoogle:
		if tp < 512.0 {
			return 1600.0 * ((512.0 - tp) / 512.0) * w
		}
		if tp >= 768.0 {
			bonus := math.Min(1.0, math.Log2(tp/768.0)/4.0)
			return -280.0 * bonus * w
		}
		return 0
	default:
		if tp < 512.0 {
			return 1000.0 * ((512.0 - tp) / 512.0) * w
		}
		if tp >= 1024.0 {
			bonus := math.Min(1.0, math.Log2(tp/1024.0)/4.0)
			return -120.0 * bonus * w
		}
		return 0
	}
}

func smoothedEffectiveAvgDelayForProfile(stats WeightedStats, priorDelayMs float64, nowSec int64, profile ScoreProfile) float64 {
	trials := weightedTrialCount(stats)
	prior := priorDelayMs
	if math.IsNaN(prior) || math.IsInf(prior, 0) || prior <= 0 {
		prior = fallbackDelayMs
	}
	base := (stats.DelaySum + priorVirtualSamples*prior) / (trials + priorVirtualSamples)
	total := base + computeJitterPenaltyMs(stats) + computeRecentFailurePenaltyMs(stats, nowSec) + computeRecentFailRatePenaltyMs(stats) + computeThroughputDeltaMs(stats, profile, nowSec)
	if total < 10.0 {
		return 10.0
	}
	return total
}

func smoothedEffectiveAvgDelay(stats WeightedStats, priorDelayMs float64, nowSec int64) float64 {
	return smoothedEffectiveAvgDelayForProfile(stats, priorDelayMs, nowSec, ScoreProfileDefault)
}

func connectivityScoreFromAvgDelay(avgDelayMs float64) float64 {
	if math.IsNaN(avgDelayMs) || math.IsInf(avgDelayMs, 0) || avgDelayMs < 0 {
		return 1.0 / (1.0 + fallbackDelayMs/scoreReferenceDelayMs)
	}
	return 1.0 / (1.0 + avgDelayMs/scoreReferenceDelayMs)
}

func penalizedDelayScore(stats WeightedStats, priorDelayMs float64, nowSec int64) float64 {
	avg := smoothedEffectiveAvgDelay(stats, priorDelayMs, nowSec)
	return connectivityScoreFromAvgDelay(avg)
}

func penalizedDelayScoreForGroup(stats WeightedStats, priorDelayMs float64, nowSec int64, groupName string) float64 {
	avg := smoothedEffectiveAvgDelayForProfile(stats, priorDelayMs, nowSec, ScoreProfileForGroup(groupName))
	return connectivityScoreFromAvgDelay(avg)
}

func normalizeWeightedStatsAt(stats WeightedStats, nowSec int64) WeightedStats {
	stats.LastSuccessAt = clampTimestamp(stats.LastSuccessAt, nowSec)
	stats.LastFailureAt = clampTimestamp(stats.LastFailureAt, nowSec)
	if stats.LastSuccessAt > stats.LastFailureAt {
		stats.ConsecutiveFailures = 0
	} else {
		stats.ConsecutiveFailures = clampConsecutiveFailures(stats.ConsecutiveFailures)
	}
	tp, tpn, tpt := sanitizeThroughput(stats.ThroughputKbps, stats.ThroughputSamples, stats.ThroughputUpdatedAt, nowSec)
	stats.ThroughputKbps = tp
	stats.ThroughputSamples = tpn
	stats.ThroughputUpdatedAt = tpt
	return stats
}

func BuildScoreContext() ScoreContext {
	pricing := loadPricingConfig()
	now := time.Now()
	nowSec := now.Unix()
	dayKey := todayKey(now)

	statsMu.Lock()
	ensureStatsLoadedAt(now)
	var mapPtr uintptr
	if statsCache != nil {
		mapPtr = reflect.ValueOf(statsCache).Pointer()
	}
	mapLen := len(statsCache)
	if cachedByProxy != nil &&
		mapPtr == cachedWeightedMapPtr &&
		mapLen == cachedWeightedMapLen &&
		statsMutationSeq == cachedWeightedSeq &&
		dayKey == cachedWeightedDayKey {
		byProxy := cachedByProxy
		prior := cachedPriorDelayMs
		statsMu.Unlock()
		return ScoreContext{
			byProxy:      byProxy,
			priorDelayMs: prior,
			nowSec:       nowSec,
			pricing:      pricing,
		}
	}

	dayWeights := dayWeightTableForToday(now, dayKey)
	byProxy := make(map[string]WeightedStats, mapLen)
	for name, entry := range statsCache {
		weighted := sumWeightedDaysWithTable(entry.Days, dayWeights)
		hasDays := weighted.Success > 0 || weighted.Failure > 0
		hasThroughput := entry.ThroughputKbps > 0 && entry.ThroughputSamples > 0 && entry.ThroughputUpdatedAt > 0
		if !hasDays && !hasThroughput {
			continue
		}
		ls := entry.LastSuccessAt
		if ls < 0 {
			ls = 0
		}
		lf := entry.LastFailureAt
		if lf < 0 {
			lf = 0
		}
		cf := clampConsecutiveFailures(entry.ConsecutiveFailures)
		if ls > lf {
			cf = 0
		}
		weighted.LastSuccessAt = ls
		weighted.LastFailureAt = lf
		weighted.ConsecutiveFailures = cf
		weighted.ThroughputKbps = entry.ThroughputKbps
		weighted.ThroughputSamples = entry.ThroughputSamples
		weighted.ThroughputUpdatedAt = entry.ThroughputUpdatedAt
		byProxy[name] = weighted
	}
	prior := computePriorEffectiveDelayMsFromProxies(byProxy)
	cachedWeightedMapPtr = mapPtr
	cachedWeightedMapLen = mapLen
	cachedWeightedSeq = statsMutationSeq
	cachedWeightedDayKey = dayKey
	cachedByProxy = byProxy
	cachedPriorDelayMs = prior
	statsMu.Unlock()

	return ScoreContext{
		byProxy:      byProxy,
		priorDelayMs: prior,
		nowSec:       nowSec,
		pricing:      pricing,
	}
}

func (ctx ScoreContext) nowUnix() int64 {
	if ctx.nowSec > 0 {
		return ctx.nowSec
	}
	return time.Now().Unix()
}

func (ctx ScoreContext) ScoreFor(proxyName string) float64 {
	return ctx.ScoreForProfile(proxyName, ScoreProfileDefault)
}

func (ctx ScoreContext) ScoreForGroup(proxyName, groupName string) float64 {
	return ctx.ScoreForProfile(proxyName, ScoreProfileForGroup(groupName))
}

func (ctx ScoreContext) ScoreForProfile(proxyName string, profile ScoreProfile) float64 {
	return connectivityScoreFromAvgDelay(ctx.EffectiveDelayForProfile(proxyName, profile))
}

// EffectiveDelayFor exposes the cost-adjusted sort delay for the default group.
func (ctx ScoreContext) EffectiveDelayFor(proxyName string) float64 {
	return ctx.EffectiveDelayForProfile(proxyName, ScoreProfileDefault)
}

// QualityEffectiveDelayForGroup computes pure connectivity effective delay without price bias.
func (ctx ScoreContext) QualityEffectiveDelayForGroup(proxyName, groupName string) float64 {
	nowSec := ctx.nowUnix()
	stats := normalizeWeightedStatsAt(ctx.byProxy[proxyName], nowSec)
	return smoothedEffectiveAvgDelayForProfile(stats, ctx.priorDelayMs, nowSec, ScoreProfileForGroup(groupName))
}

func (ctx ScoreContext) EffectiveDelayForGroup(proxyName, groupName string) float64 {
	return ctx.EffectiveDelayForProfile(proxyName, ScoreProfileForGroup(groupName))
}

func (ctx ScoreContext) EffectiveDelayForProfile(proxyName string, profile ScoreProfile) float64 {
	nowSec := ctx.nowUnix()
	stats, ok := ctx.byProxy[proxyName]
	if ok {
		stats = normalizeWeightedStatsAt(stats, nowSec)
	}
	hasSamples := ok && (stats.Success > 0 || stats.Failure > 0)
	quality := smoothedEffectiveAvgDelayForProfile(stats, ctx.priorDelayMs, nowSec, profile)
	if !ctx.pricing.IsEffective() {
		return quality
	}
	costFactor := ctx.pricing.ResolveCostFactor(proxyName)
	return ctx.pricing.ApplyCostAdjustment(quality, costFactor, hasSamples, profile)
}

// EvaluateForProfile computes displayed quality delay, displayed 0-100 score,
// and sort rank score in a single map lookup and formula pass.
func (ctx ScoreContext) EvaluateForProfile(proxyName string, profile ScoreProfile) (effectiveDelayMs int, displayScore int, rankScore float64) {
	nowSec := ctx.nowUnix()
	stats, ok := ctx.byProxy[proxyName]
	if ok {
		stats = normalizeWeightedStatsAt(stats, nowSec)
	}
	hasSamples := ok && (stats.Success > 0 || stats.Failure > 0)
	quality := smoothedEffectiveAvgDelayForProfile(stats, ctx.priorDelayMs, nowSec, profile)
	adjusted := quality
	if ctx.pricing.IsEffective() {
		costFactor := ctx.pricing.ResolveCostFactor(proxyName)
		adjusted = ctx.pricing.ApplyCostAdjustment(quality, costFactor, hasSamples, profile)
	}
	rankScore = connectivityScoreFromAvgDelay(adjusted)
	if !hasSamples {
		return -1, -1, rankScore
	}
	if math.IsNaN(quality) || math.IsInf(quality, 0) || quality < 0 {
		effectiveDelayMs = -1
	} else {
		effectiveDelayMs = int(math.Round(quality))
	}
	ds := displayScoreFromAvgDelay(adjusted)
	if math.IsNaN(ds) || math.IsInf(ds, 0) || ds < 0 {
		displayScore = -1
	} else {
		displayScore = int(math.Round(ds))
	}
	return effectiveDelayMs, displayScore, rankScore
}

// CostFactorFor returns the resolved cost multiplier for proxyName.
func (ctx ScoreContext) CostFactorFor(proxyName string) float64 {
	if !ctx.pricing.IsEffective() {
		return 1.0
	}
	return ctx.pricing.ResolveCostFactor(proxyName)
}

// DisplayedEffectiveDelayMs is the card number. -1 means this node has no
// samples of its own, so the global prior must not be shown as its delay.
func (ctx ScoreContext) DisplayedEffectiveDelayMs(proxyName string) int {
	return ctx.DisplayedEffectiveDelayMsForProfile(proxyName, ScoreProfileDefault)
}

// DisplayedEffectiveDelayMsForGroup returns the pure quality effective delay
// (without price bias) so delay mode continues showing real network latency.
func (ctx ScoreContext) DisplayedEffectiveDelayMsForGroup(proxyName, groupName string) int {
	return ctx.DisplayedEffectiveDelayMsForProfile(proxyName, ScoreProfileForGroup(groupName))
}

func (ctx ScoreContext) DisplayedEffectiveDelayMsForProfile(proxyName string, profile ScoreProfile) int {
	stats, ok := ctx.byProxy[proxyName]
	if !ok || (stats.Success <= 0 && stats.Failure <= 0) {
		return -1
	}
	ms := smoothedEffectiveAvgDelayForProfile(stats, ctx.priorDelayMs, ctx.nowUnix(), profile)
	if math.IsNaN(ms) || math.IsInf(ms, 0) || ms < 0 {
		return -1
	}
	return int(math.Round(ms))
}

// DisplayedScoreForGroup returns the rounded 0-100 cost-adjusted display score
// matching sort order, or -1 when the node has no samples of its own.
func (ctx ScoreContext) DisplayedScoreForGroup(proxyName, groupName string) int {
	return ctx.DisplayedScoreForProfile(proxyName, ScoreProfileForGroup(groupName))
}

func (ctx ScoreContext) DisplayedScoreForProfile(proxyName string, profile ScoreProfile) int {
	stats, ok := ctx.byProxy[proxyName]
	if !ok || (stats.Success <= 0 && stats.Failure <= 0) {
		return -1
	}
	ms := ctx.EffectiveDelayForProfile(proxyName, profile)
	score := displayScoreFromAvgDelay(ms)
	if math.IsNaN(score) || math.IsInf(score, 0) || score < 0 {
		return -1
	}
	return int(math.Round(score))
}

func ensureStatsLoaded() {
	ensureStatsLoadedAt(time.Now())
}

func ensureStatsLoadedAt(now time.Time) {
	if statsLoaded {
		return
	}
	statsCache = make(map[string]proxyConnectivityEntry)
	statsLastOthers = nil
	statsHasBaseline = false
	statsResets = make(map[string]resetGeneration)
	statsClearAll = resetGeneration{}
	statsDirty = false
	statsPassiveDirty = false
	lastPrunedDay = ""

	raw, err := os.ReadFile(statsFilePath())
	if err == nil && len(raw) > 0 {
		var file statsFileV2
		if json.Unmarshal(raw, &file) == nil && file.V == 2 && file.Data != nil {
			statsCache = pruneStatsData(file.Data, now)
			if file.Sync != nil {
				statsLastOthers = pruneStatsData(file.Sync.LastOthers, now)
				if sanitized, sanitizeErr := sanitizeResetWatermarks(
					file.Sync.ResetWatermarks,
				); sanitizeErr == nil {
					statsResets = sanitized
				} else {
					// Preserve invalid/oversized state so later merge/reset operations fail
					// closed instead of silently forgetting every reset watermark.
					statsResets = file.Sync.ResetWatermarks
				}
				if sanitized, sanitizeErr := sanitizeClearAll(file.Sync.ClearAll); sanitizeErr == nil {
					statsClearAll = sanitized
				} else {
					statsClearAll = file.Sync.ClearAll
				}
				statsHasBaseline = true
			}
		} else {
			var legacy map[string]legacyEntry
			if json.Unmarshal(raw, &legacy) == nil {
				today := todayKey(now)
				for name, entry := range legacy {
					s := clampSafeCount(entry.Success)
					f := clampSafeCount(entry.Failure)
					if s == 0 && f == 0 {
						continue
					}
					statsCache[name] = proxyConnectivityEntry{
						Days: map[string]dayCounts{
							today: {Success: s, Failure: f},
						},
					}
				}
			}
		}
	}

	if statsCache == nil {
		statsCache = make(map[string]proxyConnectivityEntry)
	}
	if pruneExpiredEntries(now) {
		_ = persistConnectivityStats()
	}
	lastPrunedDay = todayKey(now)
	bumpStatsMutationLocked()
	statsLoaded = true
}

func encodeConnectivityStatsData(
	data map[string]proxyConnectivityEntry,
	lastOthers map[string]proxyConnectivityEntry,
	resetWatermarks map[string]resetGeneration,
	clearAll resetGeneration,
	hasBaseline bool,
) ([]byte, error) {
	payload := statsFileV2{V: 2, Data: data}
	if hasBaseline || len(resetWatermarks) > 0 || clearAll.Counter > 0 {
		payload.Sync = &statsSyncState{
			LastOthers:      lastOthers,
			ResetWatermarks: resetWatermarks,
			ClearAll:        clearAll,
		}
	}
	return json.Marshal(payload)
}

func writeConnectivityStatsBytes(encoded []byte) error {
	path := statsFilePath()
	temporary, err := os.CreateTemp(filepath.Dir(path), ".proxy-connectivity-stats-*.tmp")
	if err != nil {
		return err
	}
	temporaryPath := temporary.Name()
	defer os.Remove(temporaryPath)

	if err := temporary.Chmod(0o644); err != nil {
		_ = temporary.Close()
		return err
	}
	if _, err := temporary.Write(encoded); err != nil {
		_ = temporary.Close()
		return err
	}
	if err := temporary.Sync(); err != nil {
		_ = temporary.Close()
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	return os.Rename(temporaryPath, path)
}

func writeEncodedStatsForSeq(encoded []byte, seq uint64) error {
	persistDiskMu.Lock()
	defer persistDiskMu.Unlock()
	if seq > 0 && seq < persistLatestSeq {
		// A newer mutation (such as ClearAllWithResets or MergeRaw) has already
		// persisted to disk; never let an older snapshot clobber it.
		return nil
	}
	if err := writeConnectivityStatsBytes(encoded); err != nil {
		return err
	}
	if seq > persistLatestSeq {
		persistLatestSeq = seq
	}
	return nil
}

func persistConnectivityStatsDataWithSeq(
	data map[string]proxyConnectivityEntry,
	lastOthers map[string]proxyConnectivityEntry,
	resetWatermarks map[string]resetGeneration,
	clearAll resetGeneration,
	hasBaseline bool,
	seq uint64,
) error {
	encoded, err := encodeConnectivityStatsData(data, lastOthers, resetWatermarks, clearAll, hasBaseline)
	if err != nil {
		return err
	}
	return writeEncodedStatsForSeq(encoded, seq)
}

func persistConnectivityStatsData(
	data map[string]proxyConnectivityEntry,
	lastOthers map[string]proxyConnectivityEntry,
	resetWatermarks map[string]resetGeneration,
	clearAll resetGeneration,
	hasBaseline bool,
) error {
	return persistConnectivityStatsDataWithSeq(data, lastOthers, resetWatermarks, clearAll, hasBaseline, 0)
}

func persistConnectivityStats() error {
	if statsCache == nil {
		return nil
	}
	seq := bumpStatsMutationLocked()
	err := persistConnectivityStatsDataWithSeq(statsCache, statsLastOthers, statsResets, statsClearAll, statsHasBaseline, seq)
	if err == nil {
		statsDirty = false
		statsPassiveDirty = false
	}
	return err
}

func flushDirtyConnectivityStats() {
	statsMu.Lock()
	if (!statsDirty && !statsPassiveDirty) || statsCache == nil {
		statsMu.Unlock()
		return
	}
	// Read statsMutationSeq directly so flushing dirty state to disk does not
	// wipe the cachedByProxy score cache.
	seq := statsMutationSeq
	encoded, encErr := encodeConnectivityStatsData(
		statsCache,
		statsLastOthers,
		statsResets,
		statsClearAll,
		statsHasBaseline,
	)
	statsMu.Unlock()
	if encErr != nil {
		return
	}
	if writeEncodedStatsForSeq(encoded, seq) == nil {
		statsMu.Lock()
		if statsMutationSeq <= seq {
			statsDirty = false
			statsPassiveDirty = false
		}
		statsMu.Unlock()
	}
}

// Flush drains queued asynchronous connectivity samples and persists dirty state to disk.
func Flush() {
	statsRecordWriter.flush()
}

// ExportRaw returns the authoritative version-2 per-day counters for WebDAV sync.
func ExportRaw() string {
	statsRecordWriter.flush()
	statsMu.Lock()
	defer statsMu.Unlock()
	ensureStatsLoaded()
	if pruneExpiredEntries(time.Now()) || statsDirty || statsPassiveDirty {
		_ = persistConnectivityStats()
	}
	payload := statsFileV2{V: 2, Data: statsCache}
	data, err := json.Marshal(payload)
	if err != nil {
		return `{"v":2,"data":{}}`
	}
	return string(data)
}

// ReplaceRaw atomically replaces the aggregate counters after a validated merge.
func ReplaceRaw(raw string) bool {
	var payload statsFileV2
	if json.Unmarshal([]byte(raw), &payload) != nil || payload.V != 2 || payload.Data == nil {
		return false
	}
	for _, entry := range payload.Data {
		if entry.ConsecutiveFailures < 0 || entry.ThroughputKbps < 0 || entry.ThroughputSamples < 0 ||
			entry.LastSuccessAt < 0 || entry.LastFailureAt < 0 || entry.ThroughputUpdatedAt < 0 {
			return false
		}
		for _, counts := range entry.Days {
			if counts.Success < 0 || counts.Failure < 0 || counts.DelaySum < 0 ||
				counts.JitterSuccess < 0 || counts.JitterDelaySum < 0 || counts.JitterDelaySqSum < 0 {
				return false
			}
		}
	}

	statsRecordWriter.flush()
	statsMu.Lock()
	defer statsMu.Unlock()
	ensureStatsLoaded()
	now := time.Now()
	candidate := pruneStatsData(payload.Data, now)
	seq := bumpStatsMutationLocked()
	if persistConnectivityStatsDataWithSeq(candidate, statsLastOthers, statsResets, statsClearAll, statsHasBaseline, seq) != nil {
		return false
	}
	statsCache = candidate
	statsDirty = false
	statsPassiveDirty = false
	lastPrunedDay = todayKey(now)
	statsLoaded = true
	return true
}

func maxAllowedDayKey(now time.Time) string {
	return now.AddDate(0, 0, 1).Format("2006-01-02")
}

func sanitizeThroughput(tp, tpn, tpt, nowUnix int64) (int64, int64, int64) {
	tpt = clampTimestamp(tpt, nowUnix)
	if tp <= 0 || tpn <= 0 || tpt <= 0 || (nowUnix-tpt) >= throughputRetentionSecs {
		return 0, 0, 0
	}
	if tp > throughputMaxKbps {
		tp = throughputMaxKbps
	}
	if tpn > throughputMaxSamples {
		tpn = throughputMaxSamples
	}
	return tp, tpn, tpt
}

func pickNewerThroughput(tpA, tpnA, tptA, tpB, tpnB, tptB int64) (int64, int64, int64) {
	if tptB > tptA {
		return tpB, tpnB, tptB
	}
	if tptB < tptA {
		return tpA, tpnA, tptA
	}
	if tpB > tpA {
		return tpB, tpnB, tptB
	}
	if tpB == tpA && tpnB > tpnA {
		return tpB, tpnB, tptB
	}
	return tpA, tpnA, tptA
}

func pruneStatsData(
	data map[string]proxyConnectivityEntry,
	now time.Time,
) map[string]proxyConnectivityEntry {
	pruned := make(map[string]proxyConnectivityEntry)
	validDays := buildValidDaySet(now)
	nowUnix := now.Unix()
	for name, entry := range data {
		days := make(map[string]dayCounts)
		for day, counts := range entry.Days {
			if _, ok := validDays[day]; !ok {
				continue
			}
			sanitized, nonZero := sanitizeDayCounts(counts)
			if nonZero {
				days[day] = sanitized
			}
		}
		tp, tpn, tpt := sanitizeThroughput(entry.ThroughputKbps, entry.ThroughputSamples, entry.ThroughputUpdatedAt, nowUnix)
		if len(days) > 0 || tp > 0 {
			ls := lastSuccessAtOfWithNow(entry, nowUnix)
			lf := lastFailureAtOfWithNow(entry, nowUnix)
			var cleanDays map[string]dayCounts
			if len(days) > 0 {
				cleanDays = days
			}
			pruned[name] = proxyConnectivityEntry{
				Days:                cleanDays,
				LastSuccessAt:       ls,
				LastFailureAt:       lf,
				ConsecutiveFailures: consecutiveFailuresOf(entry, ls, lf),
				ThroughputKbps:      tp,
				ThroughputSamples:   tpn,
				ThroughputUpdatedAt: tpt,
			}
		}
	}
	return pruned
}

func subtractStats(
	current map[string]proxyConnectivityEntry,
	imported map[string]proxyConnectivityEntry,
) map[string]proxyConnectivityEntry {
	return subtractStatsAt(current, imported, time.Now())
}

func subtractStatsAt(
	current map[string]proxyConnectivityEntry,
	imported map[string]proxyConnectivityEntry,
	now time.Time,
) map[string]proxyConnectivityEntry {
	result := make(map[string]proxyConnectivityEntry)
	nowUnix := now.Unix()
	for name, entry := range current {
		days := make(map[string]dayCounts)
		previousEntry, hasPrevious := imported[name]
		previousDays := previousEntry.Days
		for day, counts := range entry.Days {
			previous := previousDays[day]
			own := dayCounts{
				Success:          nonNegativeSubtract(counts.Success, previous.Success),
				Failure:          nonNegativeSubtract(counts.Failure, previous.Failure),
				DelaySum:         nonNegativeSubtract(counts.DelaySum, previous.DelaySum),
				JitterSuccess:    nonNegativeSubtract(counts.JitterSuccess, previous.JitterSuccess),
				JitterDelaySum:   nonNegativeSubtract(counts.JitterDelaySum, previous.JitterDelaySum),
				JitterDelaySqSum: nonNegativeSubtract(counts.JitterDelaySqSum, previous.JitterDelaySqSum),
			}
			if own.Success > 0 || own.Failure > 0 || own.DelaySum > 0 ||
				own.JitterSuccess > 0 || own.JitterDelaySum > 0 || own.JitterDelaySqSum > 0 {
				days[day] = own
			}
		}
		ls := lastSuccessAtOfWithNow(entry, nowUnix)
		lf := lastFailureAtOfWithNow(entry, nowUnix)
		cf := consecutiveFailuresOf(entry, ls, lf)
		tp, tpn, tpt := sanitizeThroughput(entry.ThroughputKbps, entry.ThroughputSamples, entry.ThroughputUpdatedAt, nowUnix)
		if hasPrevious {
			if ls <= lastSuccessAtOfWithNow(previousEntry, nowUnix) {
				ls = 0
			}
			if lf <= lastFailureAtOfWithNow(previousEntry, nowUnix) {
				lf = 0
				cf = 0
			}
			if tpt <= clampTimestamp(previousEntry.ThroughputUpdatedAt, nowUnix) {
				tp, tpn, tpt = 0, 0, 0
			}
		}
		if len(days) > 0 || tp > 0 {
			var ownDays map[string]dayCounts
			if len(days) > 0 {
				ownDays = days
			}
			result[name] = proxyConnectivityEntry{
				Days:                ownDays,
				LastSuccessAt:       ls,
				LastFailureAt:       lf,
				ConsecutiveFailures: cf,
				ThroughputKbps:      tp,
				ThroughputSamples:   tpn,
				ThroughputUpdatedAt: tpt,
			}
		}
	}
	return result
}

func clampSafeCount(value int64) int64 {
	if value < 0 {
		return 0
	}
	if value > maxSafeCount {
		return maxSafeCount
	}
	return value
}

func clampTimestamp(ts, nowUnix int64) int64 {
	if ts <= 0 {
		return 0
	}
	if nowUnix > 0 && ts > nowUnix+maxFutureTimestampSkew {
		return nowUnix
	}
	return ts
}

func lastSuccessAtOfWithNow(entry proxyConnectivityEntry, nowUnix int64) int64 {
	return clampTimestamp(entry.LastSuccessAt, nowUnix)
}

func lastFailureAtOf(entry proxyConnectivityEntry) int64 {
	if entry.LastFailureAt < 0 {
		return 0
	}
	return entry.LastFailureAt
}

func lastFailureAtOfWithNow(entry proxyConnectivityEntry, nowUnix int64) int64 {
	return clampTimestamp(entry.LastFailureAt, nowUnix)
}

func clampConsecutiveFailures(cf int64) int64 {
	if cf < 0 {
		return 0
	}
	if cf > maxConsecutiveFailures {
		return maxConsecutiveFailures
	}
	return cf
}

func consecutiveFailuresOf(entry proxyConnectivityEntry, ls, lf int64) int64 {
	if ls > lf {
		return 0
	}
	return clampConsecutiveFailures(entry.ConsecutiveFailures)
}

func maxLastSuccessAt(left, right int64) int64 {
	if left < 0 {
		left = 0
	}
	if right < 0 {
		right = 0
	}
	if left > right {
		return left
	}
	return right
}

func nonNegativeSubtract(current, previous int64) int64 {
	if current <= previous {
		return 0
	}
	return current - previous
}

func safeAddCount(left, right int64) int64 {
	if left < 0 || right < 0 {
		return 0
	}
	if left > maxSafeCount-right {
		return maxSafeCount
	}
	return left + right
}

func sumStats(parts ...map[string]proxyConnectivityEntry) map[string]proxyConnectivityEntry {
	return sumStatsAt(time.Now(), parts...)
}

func sumStatsAt(now time.Time, parts ...map[string]proxyConnectivityEntry) map[string]proxyConnectivityEntry {
	merged := make(map[string]proxyConnectivityEntry)
	nowUnix := now.Unix()
	for _, data := range parts {
		for name, entry := range data {
			target := merged[name]
			if target.Days == nil {
				target.Days = make(map[string]dayCounts)
			}
			for day, counts := range entry.Days {
				current := target.Days[day]
				target.Days[day] = dayCounts{
					Success:          safeAddCount(current.Success, counts.Success),
					Failure:          safeAddCount(current.Failure, counts.Failure),
					DelaySum:         safeAddCount(current.DelaySum, counts.DelaySum),
					JitterSuccess:    safeAddCount(current.JitterSuccess, counts.JitterSuccess),
					JitterDelaySum:   safeAddCount(current.JitterDelaySum, counts.JitterDelaySum),
					JitterDelaySqSum: safeAddCount(current.JitterDelaySqSum, counts.JitterDelaySqSum),
				}
			}
			target.LastSuccessAt = maxLastSuccessAt(target.LastSuccessAt, entry.LastSuccessAt)
			entryLf := lastFailureAtOf(entry)
			entryCf := clampConsecutiveFailures(entry.ConsecutiveFailures)
			if entryLf > target.LastFailureAt {
				target.LastFailureAt = entryLf
				target.ConsecutiveFailures = entryCf
			} else if entryLf == target.LastFailureAt && entryCf > target.ConsecutiveFailures {
				target.ConsecutiveFailures = entryCf
			}
			eTp, eTpn, eTpt := sanitizeThroughput(entry.ThroughputKbps, entry.ThroughputSamples, entry.ThroughputUpdatedAt, nowUnix)
			target.ThroughputKbps, target.ThroughputSamples, target.ThroughputUpdatedAt = pickNewerThroughput(
				target.ThroughputKbps, target.ThroughputSamples, target.ThroughputUpdatedAt,
				eTp, eTpn, eTpt,
			)
			merged[name] = target
		}
	}
	for name, entry := range merged {
		if entry.LastSuccessAt > entry.LastFailureAt {
			entry.ConsecutiveFailures = 0
			merged[name] = entry
		}
	}
	return pruneStatsData(merged, now)
}

func decodeStatsData(raw string) (map[string]proxyConnectivityEntry, error) {
	var payload statsFileV2
	if err := json.Unmarshal([]byte(raw), &payload); err != nil {
		return nil, err
	}
	if payload.V != 2 || payload.Data == nil {
		return nil, errors.New("unsupported connectivity statistics version")
	}
	for _, entry := range payload.Data {
		if entry.ConsecutiveFailures < 0 || entry.ThroughputKbps < 0 || entry.ThroughputSamples < 0 ||
			entry.LastSuccessAt < 0 || entry.LastFailureAt < 0 || entry.ThroughputUpdatedAt < 0 {
			return nil, errors.New("negative connectivity statistics")
		}
		for _, counts := range entry.Days {
			if counts.Success < 0 || counts.Failure < 0 || counts.DelaySum < 0 ||
				counts.JitterSuccess < 0 || counts.JitterDelaySum < 0 || counts.JitterDelaySqSum < 0 {
				return nil, errors.New("negative connectivity statistics")
			}
		}
	}
	return pruneStatsData(payload.Data, time.Now()), nil
}

func encodeMergeResult(result statsSyncMergeResult) string {
	encoded, err := json.Marshal(result)
	if err != nil {
		return `{"ok":false,"error":"failed to encode connectivity merge result"}`
	}
	return string(encoded)
}

// MergeRaw owns the final local merge and persists the aggregate and imported
// baseline together. WebDAV I/O remains outside statsMu.
func MergeRaw(previousOthersRaw, remoteOthersRaw, resetWatermarksRaw string) string {
	fallbackOthers, err := decodeStatsData(previousOthersRaw)
	if err != nil {
		return encodeMergeResult(statsSyncMergeResult{OK: false, Error: err.Error()})
	}
	remoteOthers, err := decodeStatsData(remoteOthersRaw)
	if err != nil {
		return encodeMergeResult(statsSyncMergeResult{OK: false, Error: err.Error()})
	}
	incomingResets, incomingClearAll, err := decodeResetWatermarks(resetWatermarksRaw)
	if err != nil {
		return encodeMergeResult(statsSyncMergeResult{OK: false, Error: err.Error()})
	}

	statsRecordWriter.flush()
	statsMu.Lock()
	defer statsMu.Unlock()
	now := time.Now()
	ensureStatsLoadedAt(now)

	current := pruneStatsData(statsCache, now)
	var baseline map[string]proxyConnectivityEntry
	if statsHasBaseline {
		baseline = pruneStatsData(statsLastOthers, now)
	} else {
		baseline = pruneStatsData(fallbackOthers, now)
	}
	activeClearAll, err := mergeClearAll(statsClearAll, incomingClearAll)
	if err != nil {
		return encodeMergeResult(statsSyncMergeResult{OK: false, Error: err.Error()})
	}
	var activeResets map[string]resetGeneration
	if compareResetGeneration(incomingClearAll, statsClearAll) > 0 {
		// Advancing global clear-all supersedes pre-wipe per-node watermarks on this device.
		activeResets, err = sanitizeResetWatermarks(incomingResets)
	} else {
		activeResets, err = mergeResetWatermarks(statsResets, incomingResets)
	}
	if err != nil {
		return encodeMergeResult(statsSyncMergeResult{OK: false, Error: err.Error()})
	}
	imported := pruneStatsData(remoteOthers, now)
	if compareResetGeneration(statsClearAll, incomingClearAll) > 0 {
		// The caller filtered snapshots with a stale clear-all generation.
		imported = map[string]proxyConnectivityEntry{}
	} else if len(statsResets) > 0 {
		filteredImported := make(map[string]proxyConnectivityEntry, len(imported))
		for name, entry := range imported {
			if localGen, hasLocal := statsResets[name]; hasLocal {
				if incomingGen, hasIncoming := incomingResets[name]; !hasIncoming || compareResetGeneration(localGen, incomingGen) > 0 {
					continue
				}
			}
			filteredImported[name] = entry
		}
		imported = filteredImported
	}
	if compareResetGeneration(activeClearAll, statsClearAll) > 0 {
		current = map[string]proxyConnectivityEntry{}
		baseline = map[string]proxyConnectivityEntry{}
	}
	removeAdvancedResetData(current, baseline, statsResets, activeResets)
	own := pruneStatsData(subtractStatsAt(current, baseline, now), now)
	merged := sumStatsAt(now, own, imported)
	persistedBaseline := imported
	if compareResetGeneration(statsClearAll, incomingClearAll) > 0 {
		persistedBaseline = baseline
	}
	seq := bumpStatsMutationLocked()
	if err := persistConnectivityStatsDataWithSeq(merged, persistedBaseline, activeResets, activeClearAll, true, seq); err != nil {
		return encodeMergeResult(statsSyncMergeResult{OK: false, Error: err.Error()})
	}

	statsCache = merged
	statsLastOthers = persistedBaseline
	statsResets = activeResets
	statsClearAll = activeClearAll
	statsHasBaseline = true
	statsDirty = false
	statsPassiveDirty = false
	lastPrunedDay = todayKey(now)
	statsLoaded = true
	return encodeMergeResult(statsSyncMergeResult{
		OK:       true,
		Own:      own,
		Merged:   merged,
		Resets:   activeResets,
		ClearAll: activeClearAll,
	})
}

func ClearAll() {
	statsRecordWriter.flush()
	statsMu.Lock()
	defer statsMu.Unlock()
	statsCache = make(map[string]proxyConnectivityEntry)
	statsLastOthers = nil
	statsHasBaseline = false
	statsResets = make(map[string]resetGeneration)
	statsClearAll = resetGeneration{}
	statsDirty = false
	statsPassiveDirty = false
	lastPrunedDay = ""
	seq := bumpStatsMutationLocked()
	statsLoaded = true
	persistDiskMu.Lock()
	_ = os.Remove(statsFilePath())
	if seq > persistLatestSeq {
		persistLatestSeq = seq
	}
	persistDiskMu.Unlock()
}

// ClearAllWithResets clears the aggregate and stores the clear-all generation
// in the same file replacement, so older snapshots lose to the wipe.
func ClearAllWithResets(resetWatermarksRaw string) bool {
	incomingResets, incomingClearAll, err := decodeResetWatermarks(resetWatermarksRaw)
	if err != nil {
		return false
	}
	statsRecordWriter.flush()
	statsMu.Lock()
	defer statsMu.Unlock()
	ensureStatsLoaded()
	// Allow a strictly valid incoming clear-all generation to recover even if
	// local on-disk reset watermarks accumulated past maxResetEntries or corrupted.
	localClearAll, clearErr := sanitizeClearAll(statsClearAll)
	if clearErr != nil {
		if incomingClearAll.Counter < 1 {
			return false
		}
		localClearAll = resetGeneration{}
	}
	activeClearAll, err := mergeClearAll(localClearAll, incomingClearAll)
	if err != nil {
		return false
	}
	var activeResets map[string]resetGeneration
	if compareResetGeneration(activeClearAll, localClearAll) > 0 {
		// Global clear-all supersedes stale per-node reset watermarks.
		activeResets = incomingResets
	} else {
		activeResets, err = mergeResetWatermarks(statsResets, incomingResets)
		if err != nil {
			return false
		}
	}
	empty := make(map[string]proxyConnectivityEntry)
	seq := bumpStatsMutationLocked()
	if err := persistConnectivityStatsDataWithSeq(empty, empty, activeResets, activeClearAll, true, seq); err != nil {
		return false
	}
	statsCache = empty
	statsLastOthers = empty
	statsHasBaseline = true
	statsResets = activeResets
	statsClearAll = activeClearAll
	statsDirty = false
	statsPassiveDirty = false
	lastPrunedDay = ""
	statsLoaded = true
	return true
}

// ClearProxy 清空单个节点的测速联通统计。
func ClearProxy(proxyName string) {
	if proxyName == "" {
		return
	}
	statsRecordWriter.flush()
	statsMu.Lock()
	defer statsMu.Unlock()
	ensureStatsLoaded()
	if _, ok := statsCache[proxyName]; !ok {
		if statsDirty || statsPassiveDirty {
			_ = persistConnectivityStats()
		}
		return
	}
	delete(statsCache, proxyName)
	if statsHasBaseline {
		delete(statsLastOthers, proxyName)
	}
	_ = persistConnectivityStats()
}

// ClearProxyWithResets clears one node and stores its reset generation in the
// same file replacement, so a crash cannot expose the deletion without its
// reset watermark (or vice versa).
func ClearProxyWithResets(proxyName, resetWatermarksRaw string) bool {
	if proxyName == "" {
		return false
	}
	incomingResets, incomingClearAll, err := decodeResetWatermarks(resetWatermarksRaw)
	if err != nil {
		return false
	}
	statsRecordWriter.flush()
	statsMu.Lock()
	defer statsMu.Unlock()
	now := time.Now()
	ensureStatsLoadedAt(now)
	current := pruneStatsData(statsCache, now)
	baseline := pruneStatsData(statsLastOthers, now)
	activeClearAll, err := mergeClearAll(statsClearAll, incomingClearAll)
	if err != nil {
		return false
	}
	var activeResets map[string]resetGeneration
	if compareResetGeneration(activeClearAll, statsClearAll) > 0 {
		current = map[string]proxyConnectivityEntry{}
		baseline = map[string]proxyConnectivityEntry{}
		activeResets = incomingResets
	} else {
		activeResets, err = mergeResetWatermarks(statsResets, incomingResets)
		if err != nil {
			return false
		}
	}
	delete(current, proxyName)
	delete(baseline, proxyName)
	removeAdvancedResetData(current, baseline, statsResets, activeResets)
	keepSync := statsHasBaseline || len(activeResets) > 0 || activeClearAll.Counter > 0
	seq := bumpStatsMutationLocked()
	if err := persistConnectivityStatsDataWithSeq(current, baseline, activeResets, activeClearAll, keepSync, seq); err != nil {
		return false
	}
	statsCache = current
	statsLastOthers = baseline
	statsResets = activeResets
	statsClearAll = activeClearAll
	if keepSync {
		statsHasBaseline = true
	}
	statsDirty = false
	statsPassiveDirty = false
	lastPrunedDay = todayKey(now)
	statsLoaded = true
	return true
}

// ScoreRow 面板列表行。
type ScoreRow struct {
	Name                string  `json:"name"`
	Score               float64 `json:"score"`
	QualityScore        float64 `json:"qualityScore,omitempty"`
	CostFactor          float64 `json:"costFactor,omitempty"`
	WeightedSuccess     float64 `json:"weightedSuccess"`
	WeightedFailure     float64 `json:"weightedFailure"`
	EffectiveAvgDelayMs float64 `json:"effectiveAvgDelayMs"`
	LastSuccessAt       int64   `json:"lastSuccessAt,omitempty"`
	HasStats            bool    `json:"hasStats"`
}

// QueryScoreRows 按联通分降序列出节点（同分保序）。
func QueryScoreRows(names []string) []ScoreRow {
	if len(names) == 0 {
		return []ScoreRow{}
	}
	ctx := BuildScoreContext()
	pricingActive := ctx.pricing.IsEffective()
	type keyed struct {
		index     int
		rankScore float64
		row       ScoreRow
	}
	keys := make([]keyed, len(names))
	for i, name := range names {
		stats := ctx.byProxy[name]
		hasStats := stats.Success > 0 || stats.Failure > 0
		qualityAvg := smoothedEffectiveAvgDelay(stats, ctx.priorDelayMs, ctx.nowSec)
		costFactor := 1.0
		sortAvg := qualityAvg
		if pricingActive {
			costFactor = ctx.pricing.ResolveCostFactor(name)
			sortAvg = ctx.pricing.ApplyCostAdjustment(qualityAvg, costFactor, hasStats, ScoreProfileDefault)
		}
		keys[i] = keyed{
			index:     i,
			rankScore: connectivityScoreFromAvgDelay(sortAvg),
			row: ScoreRow{
				Name:                name,
				Score:               displayScoreFromAvgDelay(sortAvg),
				QualityScore:        displayScoreFromAvgDelay(qualityAvg),
				CostFactor:          costFactor,
				WeightedSuccess:     stats.Success,
				WeightedFailure:     stats.Failure,
				EffectiveAvgDelayMs: qualityAvg,
				LastSuccessAt:       stats.LastSuccessAt,
				HasStats:            hasStats,
			},
		}
	}
	sort.SliceStable(keys, func(i, j int) bool {
		a, b := keys[i], keys[j]
		if a.rankScore != b.rankScore {
			return a.rankScore > b.rankScore
		}
		return a.index < b.index
	})
	out := make([]ScoreRow, len(keys))
	for i, k := range keys {
		out[i] = k.row
	}
	return out
}
