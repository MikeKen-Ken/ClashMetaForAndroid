//go:build !(android && cmfa)

package app

func applySystemDNS([]string) {}
