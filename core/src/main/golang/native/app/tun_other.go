//go:build !(linux || android)

package app

import "net"

func querySocketUidFromProcFs(_, _ net.Addr) int {
	return -1
}
