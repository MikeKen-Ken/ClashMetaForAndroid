package tunnel

import (
	"fmt"
	"testing"

	"cfa/native/connectivity"
	"github.com/dlclark/regexp2"
	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	C "github.com/metacubex/mihomo/constant"
)

func BenchmarkDelayTestEarlyOrder2000Reverse(b *testing.B) {
	ordered := make([]string, 2000)
	for i := range ordered {
		ordered[i] = fmt.Sprintf("node-%04d", i)
	}
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		applied := 0
		early := newDelayTestEarlyOrder(ordered, 3000, func(order []string) {
			applied += len(order)
		})
		for j := len(ordered) - 1; j >= 0; j-- {
			early.onResult(ordered[j], 120)
		}
		if applied == 0 {
			b.Fatal("never applied")
		}
	}
}

func BenchmarkConvertAndSortProxies1000(b *testing.B) {
	connectivity.ClearAll()
	resetSubtitleCache()
	defer func() {
		resetSubtitleCache()
		connectivity.ClearAll()
	}()

	proxies := make([]C.Proxy, 1000)
	for i := range proxies {
		base := outbound.NewDirect()
		p := adapter.NewProxy(base)
		_ = p
		proxies[i] = &benchNamedProxy{
			Proxy: p,
			name:  fmt.Sprintf("🇯🇵 [IPLC-专线] 东京高速节点-%04d", i),
		}
	}
	pattern := regexp2.MustCompile(`\[[^\]]+\]`, regexp2.IgnoreCase|regexp2.Compiled)
	scoreCtx := connectivity.BuildScoreContext()

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		views := convertProxies(proxies, C.DefaultTestURL, pattern, scoreCtx, "Google")
		sortProxyViewsWithContext(views, Score, C.Fallback, "Google", scoreCtx)
		if len(views) != 1000 {
			b.Fatal("unexpected count")
		}
	}
}

type benchNamedProxy struct {
	C.Proxy
	name string
}

func (p *benchNamedProxy) Name() string {
	return p.name
}
