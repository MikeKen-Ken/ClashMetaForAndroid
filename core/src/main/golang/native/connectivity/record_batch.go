package connectivity

import (
	"math"
	"sync"
	"time"
)

const statsRecordBatchLimit = 64
const statsRecordBatchWindow = 5 * time.Millisecond

type statsRecordSample struct {
	name           string
	delay, timeout int
	throughputKbps int64
	at             time.Time
}

type statsRecordRequest struct {
	sample statsRecordSample
	done   chan struct{}
}

type statsRecordBatchWriter struct {
	once     sync.Once
	requests chan statsRecordRequest
}

var statsRecordWriter statsRecordBatchWriter

func (w *statsRecordBatchWriter) ensureStarted() {
	w.once.Do(func() {
		// Keep the queue bounded so a large delay test cannot grow memory
		// without limit. Acknowledgement remains synchronous: when URLTest
		// returns, its sample is already durable.
		w.requests = make(chan statsRecordRequest, statsRecordBatchLimit)
		go runStatsRecordBatches(w.requests, persistStatsRecordBatch)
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

func runStatsRecordBatches(
	requests <-chan statsRecordRequest,
	persist func([]statsRecordSample),
) {
	for first := range requests {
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
		if !timer.Stop() {
			select {
			case <-timer.C:
			default:
			}
		}

		samples := make([]statsRecordSample, len(batch))
		for i, request := range batch {
			samples[i] = request.sample
		}
		persist(samples)
		for _, request := range batch {
			if request.done != nil {
				close(request.done)
			}
		}
	}
}

func persistStatsRecordBatch(samples []statsRecordSample) {
	statsMu.Lock()
	defer statsMu.Unlock()
	ensureStatsLoaded()

	for _, sample := range samples {
		entry := statsCache[sample.name]
		nowUnix := sample.at.Unix()
		if sample.throughputKbps > 0 {
			sampleKbps := sample.throughputKbps
			if sampleKbps > throughputMaxKbps {
				sampleKbps = throughputMaxKbps
			}
			if entry.ThroughputKbps <= 0 || entry.ThroughputSamples <= 0 || entry.ThroughputUpdatedAt <= 0 ||
				(nowUnix-entry.ThroughputUpdatedAt) > throughputStaleResetSecs {
				entry.ThroughputKbps = sampleKbps
				entry.ThroughputSamples = 1
			} else {
				alpha := throughputDownAlpha
				if sampleKbps >= entry.ThroughputKbps {
					alpha = throughputUpAlpha
				}
				next := int64(math.Round(float64(entry.ThroughputKbps)*(1.0-alpha) + float64(sampleKbps)*alpha))
				if next < 1 {
					next = 1
				} else if next > throughputMaxKbps {
					next = throughputMaxKbps
				}
				entry.ThroughputKbps = next
				if entry.ThroughputSamples < throughputMaxSamples {
					entry.ThroughputSamples++
				}
			}
			if nowUnix > entry.ThroughputUpdatedAt {
				entry.ThroughputUpdatedAt = nowUnix
			}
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
			if nowUnix > entry.LastSuccessAt {
				entry.LastSuccessAt = nowUnix
			}
			entry.ConsecutiveFailures = 0
		} else {
			counts.Failure = safeAddCount(counts.Failure, 1)
			counts.DelaySum = safeAddCount(counts.DelaySum, int64(defaultPenaltyDelayMs))
			if nowUnix > entry.LastFailureAt {
				entry.LastFailureAt = nowUnix
			}
			if entry.ConsecutiveFailures < maxConsecutiveFailures {
				entry.ConsecutiveFailures++
			}
		}
		entry.Days[day] = counts
		statsCache[sample.name] = entry
	}

	pruneExpiredEntries(time.Now())
	_ = persistConnectivityStats()
}
