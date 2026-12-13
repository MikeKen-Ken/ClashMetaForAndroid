package main

//#include "bridge.h"
import "C"

import (
	"encoding/json"
	"errors"
	"unsafe"

	"cfa/native/app"
	"cfa/native/connectivity"
	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/log"
)

func openRemoteContent(url string) (int, error) {
	u := C.CString(url)
	e := (*C.char)(C.calloc(1024, 1))
	if e == nil {
		C.free(unsafe.Pointer(u))
		return -1, errors.New("out of memory allocating error buffer")
	}

	log.Debugln("Open remote url: %s", url)

	defer C.free(unsafe.Pointer(e))

	fd := C.open_content(u, e, 1024)

	if fd < 0 {
		msg := C.GoString(e)
		if msg == "" {
			msg = "open content failed"
		}
		return -1, errors.New(msg)
	}

	return int(fd), nil
}

//export notifyNetworkChanged
func notifyNetworkChanged(dnsList C.c_string) {
	d := C.GoString(dnsList)

	app.NotifyNetworkChanged(d)
}

//export notifyDnsChanged
func notifyDnsChanged(dnsList C.c_string) {
	d := C.GoString(dnsList)

	app.NotifyDnsChanged(d)
}

//export flushFakeIPCache
func flushFakeIPCache() *C.char {
	if err := app.FlushFakeIPCache(); err != nil {
		return C.CString(err.Error())
	}
	return nil
}

//export clearProxyConnectivityStats
func clearProxyConnectivityStats(resetWatermarks C.c_string) C.int {
	if connectivity.ClearAllWithResets(C.GoString(resetWatermarks)) {
		tunnel.ApplyRuntimeConnectivityOrderAll()
		return 1
	}
	return 0
}

//export clearProxyConnectivityStatsFor
func clearProxyConnectivityStatsFor(name C.c_string, resetWatermarks C.c_string) C.int {
	if connectivity.ClearProxyWithResets(C.GoString(name), C.GoString(resetWatermarks)) {
		tunnel.ApplyRuntimeConnectivityOrderAll()
		return 1
	}
	return 0
}

//export queryProxyConnectivityStats
func queryProxyConnectivityStats() *C.char {
	names := tunnel.QueryLeafProxyNames()
	rows := connectivity.QueryScoreRows(names)
	return marshalJson(rows)
}

//export exportProxyConnectivityStats
func exportProxyConnectivityStats() *C.char {
	return C.CString(connectivity.ExportRaw())
}

//export replaceProxyConnectivityStats
func replaceProxyConnectivityStats(raw C.c_string) C.int {
	if connectivity.ReplaceRaw(C.GoString(raw)) {
		tunnel.ApplyRuntimeConnectivityOrderAll()
		return 1
	}
	return 0
}

//export mergeProxyConnectivityStats
func mergeProxyConnectivityStats(previousOthers C.c_string, remoteOthers C.c_string, resetWatermarks C.c_string) *C.char {
	raw := connectivity.MergeRaw(
		C.GoString(previousOthers),
		C.GoString(remoteOthers),
		C.GoString(resetWatermarks),
	)
	var status struct {
		OK bool `json:"ok"`
	}
	if json.Unmarshal([]byte(raw), &status) == nil && status.OK {
		tunnel.ApplyRuntimeConnectivityOrderAll()
	}
	return C.CString(raw)
}

//export notifyInstalledAppsChanged
func notifyInstalledAppsChanged(uids C.c_string) {
	u := C.GoString(uids)

	app.NotifyInstallAppsChanged(u)
}

//export notifyTimeZoneChanged
func notifyTimeZoneChanged(name C.c_string, offset C.int) {
	app.NotifyTimeZoneChanged(C.GoString(name), int(offset))
}

//export queryConfiguration
func queryConfiguration() *C.char {
	response := &struct{}{}

	return marshalJson(&response)
}

func init() {
	app.ApplyContentContext(openRemoteContent)
}
