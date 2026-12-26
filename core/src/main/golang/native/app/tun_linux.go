//go:build linux || android

package app

import (
	"net"

	"cfa/native/platform"
)

func querySocketUidFromProcFs(source, target net.Addr) int {
	return platform.QuerySocketUidFromProcFs(source, target)
}
