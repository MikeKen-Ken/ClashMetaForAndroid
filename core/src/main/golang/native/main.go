package main

/*
#cgo LDFLAGS: -llog

#include "bridge.h"
*/
import "C"

import (
	"runtime"
	"runtime/debug"

	"cfa/native/config"
	"cfa/native/connectivity"
	"cfa/native/delegate"
	"cfa/native/diaglog"
	"cfa/native/platform"
	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/component/geodata"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

func main() {
	panic("Stub!")
}

//export coreInit
func coreInit(home, versionName, gitVersion C.c_string, sdkVersion C.int) {
	h := C.GoString(home)
	v := C.GoString(versionName)
	g := C.GoString(gitVersion)
	s := int(sdkVersion)

	delegate.Init(h, v, g, s)
	if limit, applied := platform.ApplyAndroidMemoryLimit(); applied {
		log.Infoln("[APP] applied Go memory limit: %d MiB", limit>>20)
	}
	delegate.SetRecordProxyConnectivityTestFunc(connectivity.RecordDelayTestResult)
	delegate.SetRecordProxyConnectivityTestAsyncFunc(connectivity.RecordDelayTestResultAsync)
	statistic.SetThroughputObserver(connectivity.RecordPassiveThroughput)

	reset()
}

//export setDiagLogDir
func setDiagLogDir(dir C.c_string) {
	diaglog.Init(C.GoString(dir))
}

//export reset
func reset() {
	diaglog.Flush()
	unsubscribeLogcat()
	unsubscribeHealthCheck()
	connectivity.Flush()
	config.LoadDefault()
	tunnel.ResetStatistic()
	tunnel.CloseAllConnections()
	geodata.ClearAllGeoCache()

	runtime.GC()
	debug.FreeOSMemory()
}

//export forceGc
func forceGc() {
	go func() {
		log.Infoln("[APP] request force GC")

		runtime.GC()
		debug.FreeOSMemory()
	}()
}
