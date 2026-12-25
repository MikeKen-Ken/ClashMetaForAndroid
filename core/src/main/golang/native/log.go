package main

//#include <stdlib.h>
//#include "bridge.h"
import "C"

import (
	"strings"
	"sync"
	"time"
	"unsafe"

	"cfa/native/delegate"
	"cfa/native/diaglog"

	"github.com/metacubex/mihomo/log"
)

type message struct {
	Level   string `json:"level"`
	Message string `json:"message"`
	Time    int64  `json:"time"`
}

func init() {
	go func() {
		sub := log.SubscribeDynamic()
		defer log.UnSubscribe(sub)

		for msg := range sub {
			if msg.LogLevel < log.Level() {
				continue
			}

			cPayload := C.CString(msg.Payload)

			switch msg.LogLevel {
			case log.INFO:
				C.log_info(cPayload)
			case log.ERROR:
				diaglog.Record(msg.LogLevel, msg.Payload)
				C.log_error(cPayload)
			case log.WARNING:
				diaglog.Record(msg.LogLevel, msg.Payload)
				C.log_warn(cPayload)
			case log.DEBUG:
				C.log_debug(cPayload)
			case log.SILENT:
				C.log_verbose(cPayload)
			default:
				C.free(unsafe.Pointer(cPayload))
			}
		}
	}()
}

var (
	logcatMu     sync.Mutex
	logcatDone   chan struct{}
	logcatRemote unsafe.Pointer
)

func stopLogcatLocked() {
	if logcatDone != nil {
		close(logcatDone)
		logcatDone = nil
	}
	logcatRemote = nil
}

//export subscribeLogcat
func subscribeLogcat(remote unsafe.Pointer) {
	logcatMu.Lock()
	stopLogcatLocked()
	done := make(chan struct{})
	logcatDone = done
	logcatRemote = remote
	logcatMu.Unlock()

	go func(remote unsafe.Pointer, done <-chan struct{}) {
		sub := log.SubscribeDynamicFiltered(func(ev log.Event) bool {
			return strings.HasPrefix(ev.Payload, "[APP]")
		})
		defer log.UnSubscribe(sub)

		defer func() {
			logcatMu.Lock()
			if logcatRemote == remote {
				logcatRemote = nil
				logcatDone = nil
			}
			logcatMu.Unlock()
			C.release_object(remote)
		}()

		for {
			select {
			case <-done:
				return
			default:
			}
			select {
			case <-done:
				return
			case msg, ok := <-sub:
				if !ok {
					return
				}
				if msg.LogLevel < log.Level() && !strings.HasPrefix(msg.Payload, "[APP]") {
					continue
				}

				rMsg := &message{
					Level:   msg.LogLevel.String(),
					Message: msg.Payload,
					Time:    time.Now().UnixNano() / 1000 / 1000,
				}

				if C.logcat_received(remote, marshalJson(rMsg)) != 0 {
					return
				}
			}
		}
	}(remote, done)

	log.Infoln("[APP] Logcat level: %s", log.Level().String())
}

//export unsubscribeLogcat
func unsubscribeLogcat() {
	logcatMu.Lock()
	defer logcatMu.Unlock()
	stopLogcatLocked()
}

type healthCheckRef struct {
	mu       sync.Mutex
	ptr      unsafe.Pointer
	refs     int
	disposed bool
}

func (r *healthCheckRef) retain() unsafe.Pointer {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.disposed || r.ptr == nil {
		return nil
	}
	r.refs++
	return r.ptr
}

func (r *healthCheckRef) release() {
	r.mu.Lock()
	r.refs--
	shouldFree := r.disposed && r.refs == 0 && r.ptr != nil
	ptr := r.ptr
	if shouldFree {
		r.ptr = nil
	}
	r.mu.Unlock()
	if shouldFree {
		C.release_object(ptr)
	}
}

func (r *healthCheckRef) dispose() {
	r.mu.Lock()
	if r.disposed {
		r.mu.Unlock()
		return
	}
	r.disposed = true
	shouldFree := r.refs == 0 && r.ptr != nil
	ptr := r.ptr
	if shouldFree {
		r.ptr = nil
	}
	r.mu.Unlock()
	if shouldFree {
		C.release_object(ptr)
	}
}

var (
	healthCheckMu  sync.Mutex
	healthCheckCur *healthCheckRef
)

//export unsubscribeHealthCheck
func unsubscribeHealthCheck() {
	healthCheckMu.Lock()
	delegate.SetHealthCheckNotifyFunc(nil)
	old := healthCheckCur
	healthCheckCur = nil
	healthCheckMu.Unlock()

	if old != nil {
		old.dispose()
	}
}

//export subscribeHealthCheck
func subscribeHealthCheck(remote unsafe.Pointer) {
	ref := &healthCheckRef{ptr: remote}

	healthCheckMu.Lock()
	old := healthCheckCur
	healthCheckCur = ref
	delegate.SetHealthCheckNotifyFunc(func(payload string) {
		cb := ref.retain()
		if cb == nil {
			return
		}
		defer ref.release()
		cPayload := C.CString(payload)
		C.health_check_triggered(cb, cPayload)
	})
	healthCheckMu.Unlock()

	if old != nil {
		old.dispose()
	}

	log.Infoln("[APP] Health check callback registered")
}
