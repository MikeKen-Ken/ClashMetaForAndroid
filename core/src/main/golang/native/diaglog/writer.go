package diaglog

import (
	"bufio"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/log"
)

const (
	// MaxFileBytes matches DiagFileLog.MAX_FILE_BYTES (256 KiB).
	MaxFileBytes = 256 * 1024
	queueCap     = 256
	maxBatchSize = 64
	timeLayout   = "2006-01-02 15:04:05.000"
)

type entry struct {
	level   log.LogLevel
	payload string
	ts      time.Time
}

// Writer asynchronously persists WARNING/ERROR core logs to a 256 KiB rolling file.
type Writer struct {
	activePath string
	backupPath string
	maxBytes   int64

	queue   chan entry
	flushCh chan chan struct{}
	stopCh  chan struct{}
	doneCh  chan struct{}

	dropped   atomic.Int64
	closed    atomic.Bool
	closeOnce sync.Once

	mu     sync.Mutex
	file   *os.File
	buf    *bufio.Writer
	written int64
}

var (
	defaultMu sync.RWMutex
	defaultW  *Writer
)

// Init initializes the package-level rolling diagnostic writer under dir.
// Re-calling Init with the same directory is a no-op; calling with a new
// directory replaces and closes the previous writer cleanly.
func Init(dir string) {
	if dir == "" {
		return
	}
	dir = filepath.Clean(dir)
	defaultMu.Lock()
	if defaultW != nil && filepath.Dir(defaultW.activePath) == dir {
		defaultMu.Unlock()
		return
	}
	old := defaultW
	defaultW = nil
	defaultMu.Unlock()

	if old != nil {
		old.Close()
	}

	w := NewWriter(dir, MaxFileBytes)
	w.writeMarker(fmt.Sprintf("=== Core diaglog started (pid=%d) ===", os.Getpid()))

	var stale *Writer
	defaultMu.Lock()
	if defaultW == nil {
		defaultW = w
	} else {
		stale = w
	}
	defaultMu.Unlock()
	if stale != nil {
		stale.Close()
	}
}

// Record enqueues a Go core log event if its level is WARNING or ERROR.
func Record(level log.LogLevel, payload string) {
	defaultMu.RLock()
	w := defaultW
	defaultMu.RUnlock()
	if w == nil {
		return
	}
	w.Record(level, payload)
}

// Flush flushes all currently queued core log entries to disk.
func Flush() {
	defaultMu.RLock()
	w := defaultW
	defaultMu.RUnlock()
	if w == nil {
		return
	}
	w.Flush()
}

// NewWriter creates a rolling core diagnostic log writer under dir.
func NewWriter(dir string, maxBytes int64) *Writer {
	if maxBytes <= 0 {
		maxBytes = MaxFileBytes
	}
	w := &Writer{
		activePath: filepath.Join(dir, "core-diag.log"),
		backupPath: filepath.Join(dir, "core-diag.log.1"),
		maxBytes:   maxBytes,
		queue:      make(chan entry, queueCap),
		flushCh:    make(chan chan struct{}, 8),
		stopCh:     make(chan struct{}),
		doneCh:     make(chan struct{}),
	}
	go w.loop()
	return w
}

// Record filters for WARNING/ERROR and enqueues without blocking callers.
func (w *Writer) Record(level log.LogLevel, payload string) {
	if level != log.WARNING && level != log.ERROR {
		return
	}
	if w.closed.Load() {
		return
	}
	item := entry{level: level, payload: payload, ts: time.Now()}
	select {
	case <-w.stopCh:
		return
	default:
	}
	select {
	case w.queue <- item:
	default:
		// Queue full: drop oldest item, count dropped lines, retry non-blocking.
		select {
		case <-w.queue:
			w.dropped.Add(1)
		default:
		}
		select {
		case w.queue <- item:
		default:
			w.dropped.Add(1)
		}
	}
}

// Flush waits until all currently queued entries have been written and flushed.
func (w *Writer) Flush() {
	done := make(chan struct{})
	select {
	case w.flushCh <- done:
	case <-w.stopCh:
		<-w.doneCh
		return
	}
	select {
	case <-done:
	case <-w.doneCh:
	}
}

// Close flushes pending entries and stops the background writer goroutine.
func (w *Writer) Close() {
	w.closeOnce.Do(func() {
		w.closed.Store(true)
		close(w.stopCh)
		<-w.doneCh
	})
}

func (w *Writer) loop() {
	defer close(w.doneCh)
	defer w.closeStream()

	for {
		select {
		case item := <-w.queue:
			w.writeBatch(item)
		case done := <-w.flushCh:
			w.drainAndFlush()
			close(done)
		case <-w.stopCh:
			w.drainAndFlush()
			return
		}
	}
}

func (w *Writer) drainAndFlush() {
	for {
		select {
		case item := <-w.queue:
			w.writeBatch(item)
		default:
			w.flushStream()
			return
		}
	}
}

func (w *Writer) writeBatch(first entry) {
	w.mu.Lock()
	defer w.mu.Unlock()

	if dropped := w.dropped.Swap(0); dropped > 0 {
		w.appendLineLocked(formatLine(time.Now(), log.WARNING, fmt.Sprintf("[DiagLog] Dropped %d queued core log lines", dropped)))
	}

	hasError := first.level == log.ERROR
	w.appendLineLocked(formatLine(first.ts, first.level, first.payload))

	for i := 1; i < maxBatchSize; i++ {
		select {
		case next := <-w.queue:
			if next.level == log.ERROR {
				hasError = true
			}
			w.appendLineLocked(formatLine(next.ts, next.level, next.payload))
		default:
			goto flush
		}
	}

flush:
	if w.buf != nil && (hasError || len(w.queue) == 0) {
		_ = w.buf.Flush()
	}
}

func (w *Writer) ensureStreamLocked() bool {
	if w.buf != nil {
		return true
	}
	if err := os.MkdirAll(filepath.Dir(w.activePath), 0o755); err != nil {
		return false
	}
	f, err := os.OpenFile(w.activePath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		return false
	}
	var sz int64
	if info, statErr := f.Stat(); statErr == nil {
		sz = info.Size()
	}
	w.file = f
	w.buf = bufio.NewWriterSize(f, 4096)
	w.written = sz
	return true
}

func (w *Writer) closeStreamLocked() {
	if w.buf != nil {
		_ = w.buf.Flush()
		w.buf = nil
	}
	if w.file != nil {
		_ = w.file.Close()
		w.file = nil
	}
}

func (w *Writer) closeStream() {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.closeStreamLocked()
}

func (w *Writer) flushStream() {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.buf != nil {
		_ = w.buf.Flush()
	}
}

func (w *Writer) appendLineLocked(line string) {
	if !w.ensureStreamLocked() {
		return
	}
	lineBytes := int64(len(line) + 1)
	if w.written > 0 && w.written+lineBytes > w.maxBytes {
		w.closeStreamLocked()
		_ = os.Remove(w.backupPath)
		if err := os.Rename(w.activePath, w.backupPath); err != nil {
			if truncErr := os.Truncate(w.activePath, 0); truncErr != nil {
				_ = os.Remove(w.activePath)
			}
		}
		w.written = 0
		if !w.ensureStreamLocked() {
			return
		}
		// Guard against runaway file growth if both rename and truncate/remove failed.
		if w.written > 0 && w.written+lineBytes > w.maxBytes {
			w.dropped.Add(1)
			return
		}
	}
	if _, err := w.buf.WriteString(line); err != nil {
		w.closeStreamLocked()
		return
	}
	if err := w.buf.WriteByte('\n'); err != nil {
		w.closeStreamLocked()
		return
	}
	w.written += lineBytes
}

func (w *Writer) writeMarker(message string) {
	w.mu.Lock()
	defer w.mu.Unlock()

	w.appendLineLocked(formatLineWithLevelChar(time.Now(), 'I', message))
	if w.buf != nil {
		_ = w.buf.Flush()
	}
}

func flattenPayload(payload string) string {
	if strings.IndexByte(payload, '\n') < 0 && strings.IndexByte(payload, '\r') < 0 {
		return strings.TrimSpace(payload)
	}
	var b strings.Builder
	b.Grow(len(payload))
	n := len(payload)
	i := 0
	wrotePart := false
	for i < n {
		lineStart := i
		for i < n && payload[i] != '\n' && payload[i] != '\r' {
			i++
		}
		part := strings.TrimSpace(payload[lineStart:i])
		if part != "" {
			if wrotePart {
				b.WriteString(" | ")
			}
			b.WriteString(part)
			wrotePart = true
		}
		for i < n && (payload[i] == '\n' || payload[i] == '\r') {
			i++
		}
	}
	return b.String()
}

func formatLineWithLevelChar(ts time.Time, ch byte, payload string) string {
	flat := flattenPayload(payload)
	// len(timeLayout) == 23, len(" [W] [Core] ") == 12
	buf := make([]byte, 0, 23+12+len(flat))
	buf = ts.AppendFormat(buf, timeLayout)
	buf = append(buf, ' ', '[', ch, ']', ' ', '[', 'C', 'o', 'r', 'e', ']', ' ')
	buf = append(buf, flat...)
	return string(buf)
}

func formatLine(ts time.Time, level log.LogLevel, payload string) string {
	ch := byte('W')
	if level == log.ERROR {
		ch = 'E'
	}
	return formatLineWithLevelChar(ts, ch, payload)
}
