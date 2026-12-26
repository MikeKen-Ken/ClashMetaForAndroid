package platform

import (
	"bufio"
	"io"
	"math"
	"os"
	"runtime/debug"
	"strconv"
	"strings"
)

const (
	androidMemTierLowMaxBytes = int64(4) << 30
	androidMemTierMidMaxBytes = int64(8) << 30

	androidLimitLow  = int64(64) << 20
	androidLimitMid  = int64(96) << 20
	androidLimitHigh = int64(128) << 20
)

// ParseProcMemTotalBytes parses the MemTotal field from Linux /proc/meminfo.
func ParseProcMemTotalBytes(r io.Reader) (int64, bool) {
	scanner := bufio.NewScanner(r)
	for scanner.Scan() {
		line := scanner.Text()
		if !strings.HasPrefix(line, "MemTotal:") {
			continue
		}
		fields := strings.Fields(strings.TrimPrefix(line, "MemTotal:"))
		if len(fields) < 2 {
			return 0, false
		}
		val, err := strconv.ParseInt(fields[0], 10, 64)
		if err != nil || val <= 0 {
			return 0, false
		}

		var mult int64 = 1
		switch strings.ToLower(fields[1]) {
		case "b":
			mult = 1
		case "kb", "kib":
			mult = 1 << 10
		case "mb", "mib":
			mult = 1 << 20
		case "gb", "gib":
			mult = 1 << 30
		default:
			return 0, false
		}
		if val > math.MaxInt64/mult {
			return 0, false
		}
		return val * mult, true
	}
	return 0, false
}

// SelectAndroidMemoryLimit picks a tiered Go soft memory limit for Android
// based on total physical RAM, falling back to 96 MiB when unknown.
func SelectAndroidMemoryLimit(totalBytes int64) int64 {
	if totalBytes <= 0 {
		return androidLimitMid
	}
	switch {
	case totalBytes <= androidMemTierLowMaxBytes:
		return androidLimitLow
	case totalBytes <= androidMemTierMidMaxBytes:
		return androidLimitMid
	default:
		return androidLimitHigh
	}
}

// SelectAndroidTunProcessors scales gVisor TUN ProcessorsPerChannel by device RAM:
// low-RAM devices (<= 4 GiB) use 1 worker to curb memory/GC pressure; higher-RAM
// devices and unknown RAM keep 2 workers for throughput.
func SelectAndroidTunProcessors(totalBytes int64) int {
	if totalBytes > 0 && totalBytes <= androidMemTierLowMaxBytes {
		return 1
	}
	return 2
}

// AndroidTunProcessors returns the RAM-tiered gVisor TUN worker count for this device.
func AndroidTunProcessors() int {
	totalBytes, _ := readProcMemTotalBytes()
	return SelectAndroidTunProcessors(totalBytes)
}

func readProcMemTotalBytes() (int64, bool) {
	f, err := os.Open("/proc/meminfo")
	if err != nil {
		return 0, false
	}
	defer func() {
		_ = f.Close()
	}()
	return ParseProcMemTotalBytes(f)
}

func applyAndroidMemoryLimitWith(envVal string, readMemTotal func() (int64, bool), setter func(int64) int64) (int64, bool) {
	if strings.TrimSpace(envVal) != "" {
		return 0, false
	}
	totalBytes, _ := readMemTotal()
	limit := SelectAndroidMemoryLimit(totalBytes)
	setter(limit)
	return limit, true
}

// ApplyAndroidMemoryLimit configures Go's soft memory limit for Android
// unless the caller already supplied GOMEMLIMIT in the environment.
func ApplyAndroidMemoryLimit() (int64, bool) {
	return applyAndroidMemoryLimitWith(os.Getenv("GOMEMLIMIT"), readProcMemTotalBytes, debug.SetMemoryLimit)
}
