package connectivity

import (
	"math"
	"sync"
	"sync/atomic"
	"time"
)

const (
	statsRecordBatchLimit  = 64
	statsRecordQueueCap    = 512
	statsRecordBatchWindow = 5 * time.Millisecond
	statsAsyncFlushDelay   = 15 * time.Second
	statsPassiveFlushDelay = 3 * time.Minute
)

type statsRecordSample struct {
	name           string
	delay, timeout int
	throughputKbps int64
	at             time.Time
}

type statsRecordRequest struct {
	sample    statsRecordSample
	done      chan struct{}
	flushOnly bool
}

type statsRecordBatchWriter struct {
	once     sync.Once
	started  atomic.Bool
	requests chan statsRecordRequest
}

var statsRecordWriter statsRecordBatchWriter

func (w *statsRecordBatchWriter) ensureStarted() {
	w.once.Do(func() {
		// Keep the queue bounded so a large delay test cannot grow memory
		// without limit. Acknowledgement remains synchronous: when URLTest
		// returns, its sample is already durable.
		w.requests = make(chan statsRecordRequest, statsRecordQueueCap)
		w.started.Store(true)
		go runStatsRecordBatchesWithFlushDelays(
			w.requests,
			persistStatsRecordBatchWithMode,
			flushDirtyConnectivityStats,
			statsAsyncFlushDelay,
			statsPassiveFlushDelay,
		)
	})
}

func (w *statsRecordBatchWriter) record(sample statsRecordSample) {
	w.ensureStarted()
	done := make(chan struct{})
	w.requests <- statsRecordRequest{sample: sample, done: done}
	<-done
}

func (w *statsRecordBatchWriter) recordAsync(sample statsRecordSample) {
	w.ensureStarted()
	select {
	case w.requests <- statsRecordRequest{sample: sample}:
	default:
	}
}

func (w *statsRecordBatchWriter) flush() {
	if !w.started.Load() {
		flushDirtyConnectivityStats()
		return
	}
	done := make(chan struct{})
	w.requests <- statsRecordRequest{flushOnly: true, done: done}
	<-done
}

func stopTimer(t *time.Timer) {
	if t == nil {
		return
	}
	if !t.Stop() {
		select {
		case <-t.C:
		default:
		}
	}
}

func runStatsRecordBatches(
	requests <-chan statsRecordRequest,
	persist func([]statsRecordSample),
) {
	runStatsRecordBatchesWithFlush(
		requests,
		func(samples []statsRecordSample, _ bool) {
			persist(samples)
		},
		nil,
		0,
	)
}

func runStatsRecordBatchesWithFlush(
	requests <-chan statsRecordRequest,
	persist func([]statsRecordSample, bool),
	flushDirty func(),
	asyncFlushDelay time.Duration,
) {
	runStatsRecordBatchesWithFlushDelays(
		requests,
		persist,
		flushDirty,
		asyncFlushDelay,
		asyncFlushDelay,
	)
}

func runStatsRecordBatchesWithFlushDelays(
	requests <-chan statsRecordRequest,
	persist func([]statsRecordSample, bool),
	flushDirty func(),
	asyncFlushDelay time.Duration,
	passiveFlushDelay time.Duration,
) {
	var activeTimer *time.Timer
	var activeC <-chan time.Time
	var passiveTimer *time.Timer
	var passiveC <-chan time.Time

	stopAllTimers := func() {
		stopTimer(activeTimer)
		activeTimer = nil
		activeC = nil
		stopTimer(passiveTimer)
		passiveTimer = nil
		passiveC = nil
	}

	for {
		var first statsRecordRequest
		var ok bool
		select {
		case first, ok = <-requests:
			if !ok {
				hadPending := activeTimer != nil || passiveTimer != nil
				stopAllTimers()
				if hadPending && flushDirty != nil {
					flushDirty()
				}
				return
			}
		case <-activeC:
			stopAllTimers()
			if flushDirty != nil {
				flushDirty()
			}
			continue
		case <-passiveC:
			passiveTimer = nil
			passiveC = nil
			if flushDirty != nil {
				flushDirty()
			}
			continue
		}

		batch := []statsRecordRequest{first}
		timer := time.NewTimer(statsRecordBatchWindow)
	collect:
		for len(batch) < statsRecordBatchLimit {
			select {
			case request, ok := <-requests:
				if !ok {
					break collect
				}
				batch = append(batch, request)
			case <-timer.C:
				break collect
			}
		}
		stopTimer(timer)

		hasSync := false
		hasActive := false
		hasPassive := false
		samples := make([]statsRecordSample, 0, len(batch))
		for _, request := range batch {
			if request.done != nil {
				hasSync = true
			}
			if !request.flushOnly {
				samples = append(samples, request.sample)
				if request.sample.throughputKbps > 0 {
					hasPassive = true
				} else {
					hasActive = true
				}
			}
		}
		persist(samples, hasSync)
		for _, request := range batch {
			if request.done != nil {
				close(request.done)
			}
		}

		if hasSync {
			stopAllTimers()
		} else if hasActive && flushDirty != nil && asyncFlushDelay > 0 {
			if activeTimer == nil {
				stopTimer(passiveTimer)
				passiveTimer = nil
				passiveC = nil
				activeTimer = time.NewTimer(asyncFlushDelay)
				activeC = activeTimer.C
			}
		} else if hasPassive && flushDirty != nil && passiveFlushDelay > 0 {
			if activeTimer == nil && passiveTimer == nil {
				passiveTimer = time.NewTimer(passiveFlushDelay)
				passiveC = passiveTimer.C
			}
		}
	}
}

func persistStatsRecordBatch(samples []statsRecordSample) {
	persistStatsRecordBatchWithMode(samples, true)
}

func advanceLocalSampleTimestamp(nowUnix, prev int64) int64 {
	if nowUnix > prev {
		return nowUnix
	}
	ceiling := nowUnix + maxFutureTimestampSkew
	if prev < ceiling {
		return prev + 1
	}
	return ceiling
}

func persistStatsRecordBatchWithMode(samples []statsRecordSample, syncPersist bool) {
	now := time.Now()
	statsMu.Lock()
	ensureStatsLoadedAt(now)
	if len(samples) > 0 {
		if pruneDay := todayKey(now); pruneDay != lastPrunedDay {
			pruneExpiredEntries(now)
			lastPrunedDay = pruneDay
		}
	}

	hasActiveSample := false
	hasPassiveSample := false
	for _, sample := range samples {
		entry := statsCache[sample.name]
		nowUnix := sample.at.Unix()
		entry.LastSuccessAt = lastSuccessAtOfWithNow(entry, nowUnix)
		entry.LastFailureAt = lastFailureAtOfWithNow(entry, nowUnix)
		entry.ConsecutiveFailures = consecutiveFailuresOf(entry, entry.LastSuccessAt, entry.LastFailureAt)
		if sample.throughputKbps > 0 {
			hasPassiveSample = true
			sampleKbps := sample.throughputKbps
			if sampleKbps > throughputMaxKbps {
				sampleKbps = throughputMaxKbps
			}
			tp, tpn, tpt := sanitizeThroughput(entry.ThroughputKbps, entry.ThroughputSamples, entry.ThroughputUpdatedAt, nowUnix)
			if tp <= 0 || tpn <= 0 || tpt <= 0 || (nowUnix-tpt) > throughputStaleResetSecs {
				entry.ThroughputKbps = sampleKbps
				entry.ThroughputSamples = 1
			} else {
				alpha := throughputDownAlpha
				if sampleKbps >= tp {
					alpha = throughputUpAlpha
				}
				next := int64(math.Round(float64(tp)*(1.0-alpha) + float64(sampleKbps)*alpha))
				if next < 1 {
					next = 1
				} else if next > throughputMaxKbps {
					next = throughputMaxKbps
				}
				entry.ThroughputKbps = next
				if tpn < throughputMaxSamples {
					entry.ThroughputSamples = tpn + 1
				} else {
					entry.ThroughputSamples = tpn
				}
			}
			entry.ThroughputUpdatedAt = advanceLocalSampleTimestamp(nowUnix, tpt)
			statsCache[sample.name] = entry
			continue
		}
		hasActiveSample = true
		if entry.Days == nil {
			entry.Days = make(map[string]dayCounts)
		}
		day := todayKey(sample.at)
		counts := entry.Days[day]
		if sample.delay > 0 && sample.delay < sample.timeout {
			counts.Success = safeAddCount(counts.Success, 1)
			counts.DelaySum = safeAddCount(counts.DelaySum, int64(sample.delay))
			d := int64(sample.delay)
			if d > jitterMaxSampleDelayMs {
				d = jitterMaxSampleDelayMs
			}
			counts.JitterSuccess = safeAddCount(counts.JitterSuccess, 1)
			counts.JitterDelaySum = safeAddCount(counts.JitterDelaySum, d)
			counts.JitterDelaySqSum = safeAddCount(counts.JitterDelaySqSum, d*d)
			entry.LastSuccessAt = advanceLocalSampleTimestamp(nowUnix, entry.LastSuccessAt)
			if entry.LastFailureAt >= entry.LastSuccessAt && entry.LastSuccessAt > 0 {
				entry.LastFailureAt = entry.LastSuccessAt - 1
			}
			entry.ConsecutiveFailures = 0
		} else {
			counts.Failure = safeAddCount(counts.Failure, 1)
			counts.DelaySum = safeAddCount(counts.DelaySum, int64(defaultPenaltyDelayMs))
			entry.LastFailureAt = advanceLocalSampleTimestamp(nowUnix, entry.LastFailureAt)
			if entry.LastFailureAt < entry.LastSuccessAt {
				entry.LastFailureAt = entry.LastSuccessAt
			}
			if entry.ConsecutiveFailures < maxConsecutiveFailures {
				entry.ConsecutiveFailures++
			}
		}
		entry.Days[day] = counts
		statsCache[sample.name] = entry
	}

	var seq uint64
	if len(samples) > 0 {
		if hasActiveSample {
			statsDirty = true
		}
		if hasPassiveSample {
			statsPassiveDirty = true
		}
		seq = bumpStatsMutationLocked()
	} else {
		seq = statsMutationSeq
	}
	if !syncPersist || (!statsDirty && !statsPassiveDirty) || statsCache == nil {
		statsMu.Unlock()
		return
	}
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
