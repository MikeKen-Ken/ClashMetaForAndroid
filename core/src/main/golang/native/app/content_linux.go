//go:build linux || android

package app

import "syscall"

func setNonblock(fd int) {
	_ = syscall.SetNonblock(fd, true)
}
