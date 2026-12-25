package app

import (
	"net"
	"sync/atomic"
	"testing"
	"time"
)

func TestQuerySocketUidUdpCacheAndReset(t *testing.T) {
	origPlatform := PlatformVersion()
	ApplyPlatformVersion(34)
	defer ApplyPlatformVersion(origPlatform)

	calls := 0
	ApplyTunContext(nil, func(
		protocol int,
		srcV6 bool, srcHi, srcLo uint64, srcPort int,
		dstV6 bool, dstHi, dstLo uint64, dstPort int,
	) int {
		calls++
		if srcV6 || srcHi != 0 || srcLo != 0x0a000002 || srcPort != 51234 {
			t.Fatalf("unexpected src: v6=%v hi=%x lo=%x port=%d", srcV6, srcHi, srcLo, srcPort)
		}
		if dstV6 || dstHi != 0 || dstLo != 0x01010101 || dstPort != 443 {
			t.Fatalf("unexpected dst: v6=%v hi=%x lo=%x port=%d", dstV6, dstHi, dstLo, dstPort)
		}
		return 10042
	})
	defer ApplyTunContext(nil, nil)

	src := &net.UDPAddr{IP: net.ParseIP("10.0.0.2"), Port: 51234}
	dst1 := &net.UDPAddr{IP: net.ParseIP("1.1.1.1"), Port: 443}
	dst2 := &net.UDPAddr{IP: net.ParseIP("8.8.8.8"), Port: 443}

	if uid := QuerySocketUid(src, dst1); uid != 10042 {
		t.Fatalf("first uid=%d want 10042", uid)
	}
	if uid := QuerySocketUid(src, dst2); uid != 10042 {
		t.Fatalf("second uid=%d want 10042", uid)
	}
	if calls != 1 {
		t.Fatalf("UDP cache miss: hook called %d times, want 1", calls)
	}

	// ApplyTunContext must clear UDP cache so next lookup hits new hook.
	ApplyTunContext(nil, func(
		protocol int,
		srcV6 bool, srcHi, srcLo uint64, srcPort int,
		dstV6 bool, dstHi, dstLo uint64, dstPort int,
	) int {
		calls++
		return 10099
	})
	if uid := QuerySocketUid(src, dst1); uid != 10099 {
		t.Fatalf("after reset uid=%d want 10099", uid)
	}
	if calls != 2 {
		t.Fatalf("after reset: hook called %d times, want 2", calls)
	}
}

func TestPackNetAddrUnmapAndIPv6(t *testing.T) {
	k4, ok := packNetAddr(&net.UDPAddr{IP: net.ParseIP("172.19.0.1"), Port: 53})
	if !ok || k4.isV6 || k4.hi != 0 || k4.lo != 0xac130001 || k4.port != 53 {
		t.Fatalf("unexpected v4 key: ok=%v key=%+v", ok, k4)
	}
	kmapped, ok := packNetAddr(&net.UDPAddr{IP: net.ParseIP("::ffff:172.19.0.1"), Port: 53})
	if !ok || kmapped != k4 {
		t.Fatalf("mapped v4-in-v6 mismatch: ok=%v got=%+v want=%+v", ok, kmapped, k4)
	}
	k6, ok := packNetAddr(&net.TCPAddr{IP: net.ParseIP("fe80::1"), Port: 443})
	if !ok || !k6.isV6 || k6.hi != 0xfe80000000000000 || k6.lo != 1 || k6.port != 443 {
		t.Fatalf("unexpected v6 key: ok=%v key=%+v", ok, k6)
	}
}

func TestQuerySocketUidCachesTCPAndClearsOnApply(t *testing.T) {
	prevPlatform := PlatformVersion()
	ApplyPlatformVersion(30)
	defer ApplyPlatformVersion(prevPlatform)

	var calls atomic.Int32
	ApplyTunContext(nil, func(protocol int, srcV6 bool, srcHi, srcLo uint64, srcPort int, dstV6 bool, dstHi, dstLo uint64, dstPort int) int {
		calls.Add(1)
		return 10042
	})
	defer ApplyTunContext(nil, nil)

	src := &net.TCPAddr{IP: net.ParseIP("172.19.0.1"), Port: 12345}
	dst := &net.TCPAddr{IP: net.ParseIP("1.1.1.1"), Port: 443}

	if uid := QuerySocketUid(src, dst); uid != 10042 {
		t.Fatalf("expected uid 10042, got %d", uid)
	}
	if uid := QuerySocketUid(src, dst); uid != 10042 {
		t.Fatalf("expected cached uid 10042, got %d", uid)
	}
	if got := calls.Load(); got != 1 {
		t.Fatalf("expected 1 hook call due to TCP cache, got %d", got)
	}

	// Different destination must miss TCP 4-tuple cache.
	dst2 := &net.TCPAddr{IP: net.ParseIP("8.8.8.8"), Port: 443}
	if uid := QuerySocketUid(src, dst2); uid != 10042 {
		t.Fatalf("expected uid 10042 for dst2, got %d", uid)
	}
	if got := calls.Load(); got != 2 {
		t.Fatalf("expected 2 hook calls for different dst, got %d", got)
	}

	// ApplyTunContext must clear both UDP and TCP caches.
	ApplyTunContext(nil, func(protocol int, srcV6 bool, srcHi, srcLo uint64, srcPort int, dstV6 bool, dstHi, dstLo uint64, dstPort int) int {
		calls.Add(1)
		return 10099
	})
	if uid := QuerySocketUid(src, dst); uid != 10099 {
		t.Fatalf("expected uid 10099 after ApplyTunContext reset, got %d", uid)
	}

	// Verify TTL expiry.
	tcpUidMu.Lock()
	key := tcpTupleKey{
		src: mustPackAddr(t, src),
		dst: mustPackAddr(t, dst),
	}
	tcpUidCache[key] = udpUidEntry{uid: 10099, exp: time.Now().Add(-time.Second).UnixNano()}
	tcpUidMu.Unlock()

	if uid := QuerySocketUid(src, dst); uid != 10099 {
		t.Fatalf("expected uid 10099 after expiry, got %d", uid)
	}
	if got := calls.Load(); got != 4 {
		t.Fatalf("expected 4 hook calls after expiry, got %d", got)
	}
}

func mustPackAddr(t *testing.T, addr net.Addr) udpAddrKey {
	t.Helper()
	k, ok := packNetAddr(addr)
	if !ok {
		t.Fatalf("failed to pack addr %v", addr)
	}
	return k
}
