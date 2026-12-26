package platform

import (
	"runtime/debug"
	"strings"
	"testing"
)

func TestParseProcMemTotalBytes(t *testing.T) {
	cases := []struct {
		name     string
		input    string
		want     int64
		wantOK   bool
	}{
		{
			name:   "standard android meminfo",
			input:  "MemTotal:        7712480 kB\nMemFree:          401232 kB\n",
			want:   7712480 * 1024,
			wantOK: true,
		},
		{
			name:   "megabytes unit",
			input:  "MemTotal: 4096 MB\n",
			want:   4096 << 20,
			wantOK: true,
		},
		{
			name:   "missing memtotal",
			input:  "MemFree: 1024 kB\n",
			want:   0,
			wantOK: false,
		},
		{
			name:   "zero value",
			input:  "MemTotal: 0 kB\n",
			want:   0,
			wantOK: false,
		},
		{
			name:   "malformed number",
			input:  "MemTotal: abc kB\n",
			want:   0,
			wantOK: false,
		},
		{
			name:   "unknown unit",
			input:  "MemTotal: 1024 blocks\n",
			want:   0,
			wantOK: false,
		},
		{
			name:   "missing unit",
			input:  "MemTotal: 7712480\n",
			want:   0,
			wantOK: false,
		},
		{
			name:   "overflow guard",
			input:  "MemTotal: 9223372036854775807 kB\n",
			want:   0,
			wantOK: false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, ok := ParseProcMemTotalBytes(strings.NewReader(tc.input))
			if ok != tc.wantOK || got != tc.want {
				t.Fatalf("ParseProcMemTotalBytes() = (%d, %v), want (%d, %v)", got, ok, tc.want, tc.wantOK)
			}
		})
	}
}

func TestSelectAndroidMemoryLimit(t *testing.T) {
	cases := []struct {
		totalBytes int64
		wantLimit  int64
	}{
		{0, 96 << 20},
		{-1, 96 << 20},
		{3 << 30, 64 << 20},
		{4 << 30, 64 << 20},
		{(4 << 30) + 1024, 96 << 20},
		{8 << 30, 96 << 20},
		{12 << 30, 128 << 20},
	}
	for _, tc := range cases {
		if got := SelectAndroidMemoryLimit(tc.totalBytes); got != tc.wantLimit {
			t.Fatalf("SelectAndroidMemoryLimit(%d) = %d, want %d", tc.totalBytes, got, tc.wantLimit)
		}
	}
}

func TestSelectAndroidTunProcessors(t *testing.T) {
	cases := []struct {
		totalBytes int64
		want       int
	}{
		{0, 2},
		{-1, 2},
		{3 << 30, 1},
		{4 << 30, 1},
		{(4 << 30) + 1024, 2},
		{8 << 30, 2},
		{12 << 30, 2},
	}
	for _, tc := range cases {
		if got := SelectAndroidTunProcessors(tc.totalBytes); got != tc.want {
			t.Fatalf("SelectAndroidTunProcessors(%d) = %d, want %d", tc.totalBytes, got, tc.want)
		}
	}
}

func TestApplyAndroidMemoryLimitWith(t *testing.T) {
	var setCalled int64
	setter := func(limit int64) int64 {
		setCalled = limit
		return 0
	}

	// Explicit GOMEMLIMIT (including "off") must not be overridden.
	for _, env := range []string{"off", "128MiB", " 64MiB "} {
		setCalled = -1
		if limit, applied := applyAndroidMemoryLimitWith(env, func() (int64, bool) { return 4 << 30, true }, setter); applied || limit != 0 || setCalled != -1 {
			t.Fatalf("env=%q expected skip, got (%d, %v, setCalled=%d)", env, limit, applied, setCalled)
		}
	}

	// Empty GOMEMLIMIT applies tiered limit.
	setCalled = -1
	limit, applied := applyAndroidMemoryLimitWith("   ", func() (int64, bool) { return 12 << 30, true }, setter)
	if !applied || limit != 128<<20 || setCalled != 128<<20 {
		t.Fatalf("expected 128MiB applied, got (%d, %v, setCalled=%d)", limit, applied, setCalled)
	}

	// Read failure falls back to 96 MiB.
	setCalled = -1
	limit, applied = applyAndroidMemoryLimitWith("", func() (int64, bool) { return 0, false }, setter)
	if !applied || limit != 96<<20 || setCalled != 96<<20 {
		t.Fatalf("expected 96MiB fallback, got (%d, %v, setCalled=%d)", limit, applied, setCalled)
	}
}

func TestApplyAndroidMemoryLimitEnvIntegration(t *testing.T) {
	prev := debug.SetMemoryLimit(-1)
	defer debug.SetMemoryLimit(prev)

	t.Setenv("GOMEMLIMIT", "200MiB")
	if limit, applied := ApplyAndroidMemoryLimit(); applied || limit != 0 {
		t.Fatalf("expected explicit GOMEMLIMIT to skip, got (%d, %v)", limit, applied)
	}

	t.Setenv("GOMEMLIMIT", "")
	limit, applied := ApplyAndroidMemoryLimit()
	if !applied || limit <= 0 {
		t.Fatalf("expected ApplyAndroidMemoryLimit to apply positive limit, got (%d, %v)", limit, applied)
	}
	if got := debug.SetMemoryLimit(-1); got != limit {
		t.Fatalf("runtime memory limit = %d, want %d", got, limit)
	}
}
