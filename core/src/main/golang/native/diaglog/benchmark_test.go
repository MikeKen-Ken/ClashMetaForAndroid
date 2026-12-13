package diaglog

import (
	"testing"
	"time"

	"github.com/metacubex/mihomo/log"
)

func BenchmarkFormatSingleLine(b *testing.B) {
	ts := time.Date(2026, 12, 13, 10, 20, 30, 456000000, time.UTC)
	payload := "[TCP] dial Google (match RuleSet/google) 192.168.1.10:54321 --> www.googleapis.com:443 error: i/o timeout"
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		line := formatLine(ts, log.WARNING, payload)
		if len(line) == 0 {
			b.Fatal("empty")
		}
	}
}

func BenchmarkFormatMultiLine(b *testing.B) {
	ts := time.Date(2026, 12, 13, 10, 20, 30, 456000000, time.UTC)
	payload := "dial failed\n\tdial tcp 1.1.1.1:443: i/o timeout\r\n\tdial tcp [2606::1]:443: i/o timeout"
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		line := formatLine(ts, log.ERROR, payload)
		if len(line) == 0 {
			b.Fatal("empty")
		}
	}
}
