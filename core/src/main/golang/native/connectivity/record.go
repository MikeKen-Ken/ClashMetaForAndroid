package connectivity

import "time"

// RecordDelayTestResult counts every completed test symmetrically. Suppressing
// only failures biases the success probability during repeated or shared-group
// checks. Canceled/skipped tests are not observations. The v2 shared counters
// stay additive, so every device's samples still contribute to the same score.
func RecordDelayTestResult(proxyName string, delay int, timeoutMs int) {
	switch proxyName {
	case "", "DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE":
		return
	}
	if delay == -2 || delay == -1 {
		return
	}
	if timeoutMs <= 0 {
		timeoutMs = defaultPenaltyDelayMs
	}
	statsRecordWriter.record(statsRecordSample{
		name: proxyName, delay: delay, timeout: timeoutMs, at: time.Now(),
	})
}

// RecordDelayTestResultAsync enqueues a connectivity sample without blocking on
// disk fsync; statsCache updates inside the batch goroutine and flushes asynchronously.
func RecordDelayTestResultAsync(proxyName string, delay int, timeoutMs int) {
	switch proxyName {
	case "", "DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE":
		return
	}
	if delay == -2 || delay == -1 {
		return
	}
	if timeoutMs <= 0 {
		timeoutMs = defaultPenaltyDelayMs
	}
	statsRecordWriter.recordAsync(statsRecordSample{
		name: proxyName, delay: delay, timeout: timeoutMs, at: time.Now(),
	})
}

// RecordPassiveThroughput updates a proxy's asymmetric EWMA throughput estimate
// without blocking the statistic ticker.
func RecordPassiveThroughput(proxyName string, kbps int64) {
	switch proxyName {
	case "", "DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE":
		return
	}
	if kbps <= 0 {
		return
	}
	statsRecordWriter.recordAsync(statsRecordSample{
		name:           proxyName,
		throughputKbps: kbps,
		at:             time.Now(),
	})
}
