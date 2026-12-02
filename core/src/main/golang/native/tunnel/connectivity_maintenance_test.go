package tunnel

import (
	"context"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
	coreTunnel "github.com/metacubex/mihomo/tunnel"
)

func TestMaintenanceStartStopIsIdempotent(t *testing.T) {
	StopConnectivityMaintenance()
	StartConnectivityMaintenance()
	first := connectivityMaintenance.done
	StartConnectivityMaintenance()
	if first != connectivityMaintenance.done {
		t.Fatal("started duplicate loop")
	}
	StopConnectivityMaintenance()
	select {
	case <-first:
	default:
		t.Fatal("stop returned before old loop exited")
	}
	StopConnectivityMaintenance()
}

func TestAutoDelayStartGroupKeywordPriorityAndExactMatch(t *testing.T) {
	oldProxies, oldProviders := coreTunnel.Proxies(), coreTunnel.Providers()
	oldMode := coreTunnel.Mode()
	t.Cleanup(func() {
		coreTunnel.SetMode(oldMode)
		coreTunnel.UpdateProxies(oldProxies, oldProviders)
	})
	coreTunnel.SetMode(coreTunnel.Rule)

	selectGroup := &startupTestGroup{name: "00-Select", kind: C.Selector}
	autoSub := &startupTestGroup{name: "Auto-HK", kind: C.URLTest}
	autoExact := &startupTestGroup{name: "Auto", kind: C.Fallback}
	proxyGroup := &startupTestGroup{name: "Proxy-All", kind: C.Selector}

	coreTunnel.UpdateProxies(map[string]C.Proxy{
		"00-Select": startupTestProxy{group: selectGroup},
		"Auto-HK":   startupTestProxy{group: autoSub},
		"Auto":      startupTestProxy{group: autoExact},
		"Proxy-All": startupTestProxy{group: proxyGroup},
	}, nil)

	name, _ := autoDelayStartGroup()
	if name != "Auto" {
		t.Fatalf("autoDelayStartGroup() = %q, want exact match \"Auto\" over \"Auto-HK\" and \"00-Select\"", name)
	}

	coreTunnel.UpdateProxies(map[string]C.Proxy{
		"00-Proxy":  startupTestProxy{group: proxyGroup},
		"ZZ-Select": startupTestProxy{group: selectGroup},
	}, nil)
	name, _ = autoDelayStartGroup()
	if name != "ZZ-Select" {
		t.Fatalf("autoDelayStartGroup() = %q, want \"ZZ-Select\" (select keyword beats proxy keyword)", name)
	}
}

func TestMaybeProbeAutoDelayCapsDueOnShortenedInterval(t *testing.T) {
	oldEnabled := autoDelayEnabled.Load()
	oldMinutes := int(autoDelayMinutes.Load())
	oldStatus := coreTunnel.Status()
	t.Cleanup(func() {
		SetAutoDelayDetection(oldEnabled, oldMinutes)
		resetAutoDelaySchedule()
		if oldStatus == coreTunnel.Suspend {
			coreTunnel.OnSuspend()
		} else if oldStatus == coreTunnel.Inner {
			coreTunnel.OnInnerLoading()
		}
	})

	coreTunnel.OnRunning()
	resetAutoDelaySchedule()
	SetAutoDelayDetection(true, 60)

	t0 := time.Date(2026, 7, 5, 12, 0, 0, 0, time.UTC)
	maybeProbeAutoDelay(context.Background(), t0)
	wantInitial := t0.Add(60 * time.Minute)
	if !autoDelayNextDue.Equal(wantInitial) {
		t.Fatalf("initial due = %v, want %v", autoDelayNextDue, wantInitial)
	}

	// Shorten interval to 1 minute; next tick at t0+2m must cap due to t0+3m.
	SetAutoDelayDetection(true, 1)
	t1 := t0.Add(2 * time.Minute)
	maybeProbeAutoDelay(context.Background(), t1)
	wantCapped := t1.Add(1 * time.Minute)
	if !autoDelayNextDue.Equal(wantCapped) {
		t.Fatalf("capped due = %v, want %v", autoDelayNextDue, wantCapped)
	}

	// StartConnectivityMaintenance must reset autoDelayNextDue to zero.
	StopConnectivityMaintenance()
	StartConnectivityMaintenance()
	if !autoDelayNextDue.IsZero() {
		t.Fatalf("expected autoDelayNextDue to be reset on StartConnectivityMaintenance, got %v", autoDelayNextDue)
	}
	StopConnectivityMaintenance()
}
