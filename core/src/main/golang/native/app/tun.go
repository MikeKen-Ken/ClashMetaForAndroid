package app

import (
	"encoding/binary"
	"net"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

const (
	udpUidCacheTTL = 2 * time.Second
	udpUidCacheCap = 256
)

type udpAddrKey struct {
	hi   uint64
	lo   uint64
	port uint16
	isV6 bool
}

type udpUidEntry struct {
	uid int
	exp int64
}

type tunHooks struct {
	markSocket func(fd int)
	querySocketUid func(
		protocol int,
		srcV6 bool, srcHi, srcLo uint64, srcPort int,
		dstV6 bool, dstHi, dstLo uint64, dstPort int,
	) int
}

var (
	currentTunHooks atomic.Pointer[tunHooks]

	udpUidMu    sync.RWMutex
	udpUidCache = make(map[udpAddrKey]udpUidEntry)
)

func packNetAddr(addr net.Addr) (udpAddrKey, bool) {
	var ip net.IP
	var port int

	switch a := addr.(type) {
	case *net.TCPAddr:
		if a == nil {
			return udpAddrKey{}, false
		}
		ip = a.IP
		port = a.Port
	case *net.UDPAddr:
		if a == nil {
			return udpAddrKey{}, false
		}
		ip = a.IP
		port = a.Port
	default:
		return udpAddrKey{}, false
	}

	if ip == nil || port < 0 || port > 65535 {
		return udpAddrKey{}, false
	}

	if ip4 := ip.To4(); ip4 != nil {
		return udpAddrKey{
			hi:   0,
			lo:   uint64(binary.BigEndian.Uint32(ip4)),
			port: uint16(port),
			isV6: false,
		}, true
	}

	ip16 := ip.To16()
	if ip16 == nil {
		return udpAddrKey{}, false
	}
	return udpAddrKey{
		hi:   binary.BigEndian.Uint64(ip16[:8]),
		lo:   binary.BigEndian.Uint64(ip16[8:16]),
		port: uint16(port),
		isV6: true,
	}, true
}

func clearUdpUidCache() {
	udpUidMu.Lock()
	clear(udpUidCache)
	udpUidMu.Unlock()
}

func MarkSocket(fd int) {
	if hooks := currentTunHooks.Load(); hooks != nil && hooks.markSocket != nil {
		hooks.markSocket(fd)
	}
}

func QuerySocketUid(source, target net.Addr) int {
	if source == nil || target == nil {
		return -1
	}

	var protocol int
	isUDP := false

	switch source.Network() {
	case "udp", "udp4", "udp6":
		protocol = syscall.IPPROTO_UDP
		isUDP = true
	case "tcp", "tcp4", "tcp6":
		protocol = syscall.IPPROTO_TCP
	default:
		return -1
	}

	srcKey, srcOk := packNetAddr(source)
	var dstKey udpAddrKey
	var dstOk bool
	if isUDP && srcOk {
		now := time.Now().UnixNano()
		udpUidMu.RLock()
		ent, ok := udpUidCache[srcKey]
		udpUidMu.RUnlock()
		if ok && ent.exp > now {
			return ent.uid
		}
	}

	var uid int
	if PlatformVersion() < 29 {
		uid = querySocketUidFromProcFs(source, target)
	} else if hooks := currentTunHooks.Load(); hooks != nil && hooks.querySocketUid != nil {
		if !srcOk {
			return -1
		}
		dstKey, dstOk = packNetAddr(target)
		if !dstOk {
			return -1
		}
		uid = hooks.querySocketUid(
			protocol,
			srcKey.isV6, srcKey.hi, srcKey.lo, int(srcKey.port),
			dstKey.isV6, dstKey.hi, dstKey.lo, int(dstKey.port),
		)
	} else {
		return -1
	}

	if isUDP && srcOk && uid >= 0 {
		now := time.Now().UnixNano()
		udpUidMu.Lock()
		if len(udpUidCache) >= udpUidCacheCap {
			for k, v := range udpUidCache {
				if v.exp <= now {
					delete(udpUidCache, k)
				}
			}
			if len(udpUidCache) >= udpUidCacheCap {
				clear(udpUidCache)
			}
		}
		udpUidCache[srcKey] = udpUidEntry{uid: uid, exp: now + int64(udpUidCacheTTL)}
		udpUidMu.Unlock()
	}
	return uid
}

func ApplyTunContext(
	markSocket func(fd int),
	querySocketUid func(int, bool, uint64, uint64, int, bool, uint64, uint64, int) int,
) {
	if markSocket == nil {
		markSocket = func(fd int) {}
	}

	if querySocketUid == nil {
		querySocketUid = func(int, bool, uint64, uint64, int, bool, uint64, uint64, int) int { return -1 }
	}

	clearUdpUidCache()
	currentTunHooks.Store(&tunHooks{
		markSocket:     markSocket,
		querySocketUid: querySocketUid,
	})
}

func init() {
	ApplyTunContext(nil, nil)
}
