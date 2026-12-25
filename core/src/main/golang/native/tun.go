package main

//#include "bridge.h"
import "C"

import (
	"context"
	"io"
	"sync"
	"sync/atomic"
	"time"
	"unsafe"

	"golang.org/x/sync/semaphore"

	"cfa/native/app"
	"cfa/native/connectivity"
	"cfa/native/tun"
)

const (
	markSocketConcurrency = 32
	uidQueryConcurrency   = 16
	uidQueryTimeout       = 40 * time.Millisecond
)

var rTunLock sync.Mutex
var rTun *remoteTun

type remoteTun struct {
	closer   io.Closer
	callback unsafe.Pointer

	closed    atomic.Bool
	markLimit *semaphore.Weighted
	uidLimit  *semaphore.Weighted
}

func (t *remoteTun) markSocket(fd int) {
	_ = t.markLimit.Acquire(context.Background(), 1)
	defer t.markLimit.Release(1)

	if t.closed.Load() || t.callback == nil {
		return
	}

	C.mark_socket(t.callback, C.int(fd))
}

func (t *remoteTun) querySocketUid(
	protocol int,
	srcV6 bool, srcHi, srcLo uint64, srcPort int,
	dstV6 bool, dstHi, dstLo uint64, dstPort int,
) int {
	if t.closed.Load() {
		return -1
	}
	ctx, cancel := context.WithTimeout(context.Background(), uidQueryTimeout)
	defer cancel()
	if err := t.uidLimit.Acquire(ctx, 1); err != nil {
		return -1
	}
	defer t.uidLimit.Release(1)

	if t.closed.Load() || t.callback == nil {
		return -1
	}

	var sv6, dv6 C.int
	if srcV6 {
		sv6 = 1
	}
	if dstV6 {
		dv6 = 1
	}

	return int(C.query_socket_uid(
		t.callback,
		C.int(protocol),
		sv6, C.uint64_t(srcHi), C.uint64_t(srcLo), C.int(srcPort),
		dv6, C.uint64_t(dstHi), C.uint64_t(dstLo), C.int(dstPort),
	))
}

func (t *remoteTun) close() {
	t.closed.Store(true)
	app.ApplyTunContext(nil, nil)

	_ = t.markLimit.Acquire(context.TODO(), markSocketConcurrency)
	_ = t.uidLimit.Acquire(context.TODO(), uidQueryConcurrency)
	cb := t.callback
	t.callback = nil
	closer := t.closer
	t.closer = nil
	t.uidLimit.Release(uidQueryConcurrency)
	t.markLimit.Release(markSocketConcurrency)

	if closer != nil {
		_ = closer.Close()
	}

	if cb != nil {
		C.release_object(cb)
	}
}

//export startTun
func startTun(fd C.int, stack, gateway, portal, dns C.c_string, callback unsafe.Pointer) C.int {
	rTunLock.Lock()
	defer rTunLock.Unlock()

	if rTun != nil {
		rTun.close()
		rTun = nil
	}

	f := int(fd)
	s := C.GoString(stack)
	g := C.GoString(gateway)
	p := C.GoString(portal)
	d := C.GoString(dns)

	remote := &remoteTun{
		callback:  callback,
		markLimit: semaphore.NewWeighted(markSocketConcurrency),
		uidLimit:  semaphore.NewWeighted(uidQueryConcurrency),
	}

	app.ApplyTunContext(remote.markSocket, remote.querySocketUid)

	closer, err := tun.Start(f, s, g, p, d)
	if err != nil {
		remote.close()

		return 1
	}

	remote.closer = closer

	rTun = remote

	return 0
}

//export stopTun
func stopTun() {
	rTunLock.Lock()
	defer rTunLock.Unlock()

	if rTun != nil {
		rTun.close()
		rTun = nil
	}
	connectivity.Flush()
}
