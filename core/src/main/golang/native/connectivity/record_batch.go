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
		go runStatsRecordBatchesWithFlush(
			w.requests,
			persistStatsRecordBatchWithMode,
			flushDirtyConnectivityStats,
			statsAsyncFlushDelay,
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
	var debounceTimer *time.Timer
	var debounceC <-chan time.Time

	for {
		var first statsRecordRequest
		var ok bool
		select {
		case first, ok = <-requests:
			if !ok {
				if debounceTimer != nil {
					stopTimer(debounceTimer)
					if flushDirty != nil {
						flushDirty()
					}
				}
				return
			}
		case <-debounceC:
			debounceTimer = nil
			debounceC = nil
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
		samples := make([]statsRecordSample, 0, len(batch))
		for _, request := range batch {
			if request.done != nil {
				hasSync = true
			}
			if !request.flushOnly {
				samples = append(samples, request.sample)
			}
		}
		persist(samples, hasSync)
		for _, request := range batch {
			if request.done != nil {
				close(request.done)
			}
		}

		if hasSync {
			stopTimer(debounceTimer)
			debounceTimer = nil
			debounceC = nil
		} else if debounceTimer == nil && flushDirty != nil && asyncFlushDelay > 0 {
			debounceTimer = time.NewTimer(asyncFlushDelay)
			debounceC = debounceTimer.C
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

	for _, sample := range samples {
		entry := statsCache[sample.name]
		nowUnix := sample.at.Unix()
		entry.LastSuccessAt = lastSuccessAtOfWithNow(entry, nowUnix)
		entry.LastFailureAt = lastFailureAtOfWithNow(entry, nowUnix)
		entry.ConsecutiveFailures = consecutiveFailuresOf(entry, entry.LastSuccessAt, entry.LastFailureAt)
		if sample.throughputKbps > 0 {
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
		statsDirty = true
		seq = bumpStatsMutationLocked()
	} else {
		seq = statsMutationSeq
	}
	if !syncPersist || !statsDirty || statsCache == nil {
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
		}
		statsMu.Unlock()
	}
}
