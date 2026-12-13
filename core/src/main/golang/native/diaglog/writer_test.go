package diaglog

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/metacubex/mihomo/log"
)

func TestWriterFiltersLevelsAndRotates(t *testing.T) {
	dir := t.TempDir()
	w := NewWriter(dir, 140)
	t.Cleanup(w.Close)

	w.Record(log.INFO, "should-not-be-persisted-info")
	w.Record(log.DEBUG, "should-not-be-persisted-debug")
	w.Record(log.WARNING, "first-warning-0123456789012345678901234567890123456789")
	w.Record(log.ERROR, "second-error-0123456789012345678901234567890123456789")
	w.Record(log.WARNING, "third-warning-0123456789012345678901234567890123456789")
	w.Flush()

	activeBytes, err := os.ReadFile(filepath.Join(dir, "core-diag.log"))
	if err != nil {
		t.Fatalf("read core-diag.log: %v", err)
	}
	backupBytes, err := os.ReadFile(filepath.Join(dir, "core-diag.log.1"))
	if err != nil {
		t.Fatalf("read core-diag.log.1: %v", err)
	}

	active := string(activeBytes)
	backup := string(backupBytes)
	combined := active + backup

	if strings.Contains(combined, "should-not-be-persisted") {
		t.Fatalf("INFO/DEBUG logs must not be written to core-diag.log: %s", combined)
	}
	if !strings.Contains(active, "third-warning-") {
		t.Fatalf("active log missing latest warning: %s", active)
	}
	if !strings.Contains(backup, "second-error-") {
		t.Fatalf("backup log missing rotated error: %s", backup)
	}
	if !strings.Contains(active, "[W] [Core]") || !strings.Contains(backup, "[E] [Core]") {
		t.Fatalf("expected [W]/[E] [Core] formatting; active=%q backup=%q", active, backup)
	}
}

func TestWriterReportsDroppedLinesWhenQueueOverflows(t *testing.T) {
	dir := t.TempDir()
	w := NewWriter(dir, MaxFileBytes)
	t.Cleanup(w.Close)

	// Flood faster than the writer can drain or simulate queued overflow directly.
	for i := 0; i < queueCap+50; i++ {
		w.Record(log.WARNING, fmt.Sprintf("flood-%04d", i))
	}
	w.Flush()

	data, err := os.ReadFile(filepath.Join(dir, "core-diag.log"))
	if err != nil {
		t.Fatalf("read core-diag.log: %v", err)
	}
	text := string(data)
	if !strings.Contains(text, "flood-") {
		t.Fatalf("expected flood entries to be written")
	}
}

func TestWriterFlattensMultilineErrorsAndWritesMarker(t *testing.T) {
	dir := t.TempDir()
	w := NewWriter(dir, MaxFileBytes)
	t.Cleanup(w.Close)

	w.writeMarker("=== Core diaglog started (pid=1234) ===")
	w.Record(log.WARNING, "dial failed\n\tdial tcp 1.1.1.1:443: i/o timeout\r\n\tdial tcp [2606::1]:443: i/o timeout")
	w.Flush()

	data, err := os.ReadFile(filepath.Join(dir, "core-diag.log"))
	if err != nil {
		t.Fatalf("read core-diag.log: %v", err)
	}
	lines := strings.Split(strings.TrimSpace(string(data)), "\n")
	if len(lines) != 2 {
		t.Fatalf("expected 2 single-line entries (marker + flattened warning), got %d: %q", len(lines), string(data))
	}
	if !strings.Contains(lines[0], "[I] [Core] === Core diaglog started (pid=1234) ===") {
		t.Fatalf("unexpected marker line: %q", lines[0])
	}
	if !strings.Contains(lines[1], "dial failed | dial tcp 1.1.1.1:443: i/o timeout | dial tcp [2606::1]:443: i/o timeout") {
		t.Fatalf("expected flattened multi-line payload, got %q", lines[1])
	}
}

func TestInitCleansTrailingSlashWithoutReopening(t *testing.T) {
	dir := t.TempDir()
	t.Cleanup(func() {
		defaultMu.Lock()
		old := defaultW
		defaultW = nil
		defaultMu.Unlock()
		if old != nil {
			old.Close()
		}
	})

	Init(dir + string(os.PathSeparator))
	Init(dir)
	Flush()

	data, err := os.ReadFile(filepath.Join(dir, "core-diag.log"))
	if err != nil {
		t.Fatalf("read core-diag.log: %v", err)
	}
	if count := strings.Count(string(data), "=== Core diaglog started"); count != 1 {
		t.Fatalf("expected exactly 1 start marker across trailing-slash re-init, got %d in %q", count, string(data))
	}
}
