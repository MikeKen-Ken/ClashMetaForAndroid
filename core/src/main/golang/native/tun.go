package main

//#include "bridge.h"
import "C"

import (
	"context"
	"io"
	"sync"
	"unsafe"

	"golang.org/x/sync/semaphore"

	"cfa/native/app"
	"cfa/native/connectivity"
	"cfa/native/tun"
)

const (
	markSocketConcurrency = 16
	uidQueryConcurrency   = 8
)

var rTunLock sync.Mutex
var rTun *remoteTun

type remoteTun struct {
	closer   io.Closer
	callback unsafe.Pointer

	closed    bool
	markLimit *semaphore.Weighted
	uidLimit  *semaphore.Weighted
}

func (t *remoteTun) markSocket(fd int) {
	_ = t.markLimit.Acquire(context.Background(), 1)
	defer t.markLimit.Release(1)

	if t.closed || t.callback == nil {
		return
	}

	C.mark_socket(t.callback, C.int(fd))
}

func (t *remoteTun) querySocketUid(protocol int, source, target string) int {
	_ = t.uidLimit.Acquire(context.Background(), 1)
	defer t.uidLimit.Release(1)

	if t.closed || t.callback == nil {
		return -1
	}

	return int(C.query_socket_uid(t.callback, C.int(protocol), C.CString(source), C.CString(target)))
}

func (t *remoteTun) close() {
	app.ApplyTunContext(nil, nil)

	_ = t.markLimit.Acquire(context.TODO(), markSocketConcurrency)
	_ = t.uidLimit.Acquire(context.TODO(), uidQueryConcurrency)
	t.closed = true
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
		closed:    false,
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
