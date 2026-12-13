//go:build android && cmfa

package app

import "github.com/metacubex/mihomo/dns"

func applySystemDNS(addr []string) {
	dns.UpdateSystemDNS(addr)
}
