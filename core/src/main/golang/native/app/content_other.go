//go:build !(linux || android)

package app

func setNonblock(int) {}
