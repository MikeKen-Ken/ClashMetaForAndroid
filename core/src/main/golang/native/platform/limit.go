// +build linux

package platform

import (
	"sync/atomic"
	"syscall"
	"time"
)

const (
	okSampleIntervalNs      = int64(250 * time.Millisecond)
	blockedSampleIntervalNs = int64(50 * time.Millisecond)
)

var (
	nullFd      int
	maxFdCount  int
	lastCheckNs atomic.Int64
	lastBlocked atomic.Bool
)

func init() {
	fd, err := syscall.Open("/dev/null", syscall.O_WRONLY, 0644)
	if err != nil {
		panic(err.Error())
	}

	nullFd = fd

	var limit syscall.Rlimit

	if err := syscall.Getrlimit(syscall.RLIMIT_NOFILE, &limit); err != nil {
		maxFdCount = 1024
	} else {
		maxFdCount = int(limit.Cur)
	}

	maxFdCount = maxFdCount / 4 * 3
}

func ShouldBlockConnection() bool {
	now := time.Now().UnixNano()
	blocked := lastBlocked.Load()
	last := lastCheckNs.Load()
	interval := okSampleIntervalNs
	if blocked {
		interval = blockedSampleIntervalNs
	}
	if last != 0 && now-last < interval {
		return blocked
	}
	if !lastCheckNs.CompareAndSwap(last, now) {
		return lastBlocked.Load()
	}

	fd, err := syscall.Dup(nullFd)
	if err != nil {
		lastBlocked.Store(true)
		return true
	}

	_ = syscall.Close(fd)

	res := fd > maxFdCount
	lastBlocked.Store(res)
	return res
}
