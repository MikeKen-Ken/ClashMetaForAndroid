# Coding Standards

Repo-specific architectural and lifecycle rules evaluated during code review (loaded on demand when reviewing or modifying lifecycle, concurrency, WebSocket, Activity, or native TUN paths).

## Mihomo Core Reload & Finalizer Lifecycle

- **Keep Finalizer-managed trees acyclic**: Register callbacks on `HealthCheck` or `Provider` only against small leaf state structs with zero references to `GroupBase`, `providers`, or outer `SetFinalizer`-wrapped providers.
- **Avoid Transport closure self-capture**: Bind `dialer` and target host strings locally outside `http.Transport.DialContext` and `http3.Transport.Dial` closures so long-lived keep-alive goroutines never pin `dnsOverHTTPS`.
- **Close replaced components explicitly on reload**: When `ApplyConfig`, `ApplyRulesOnly`, or `updateDNS` replaces `ProxyProvider`, `RuleProvider`, or `dns.Resolvers`, call `Close()` on every replaced component (guard interface equality checks with `reflect.TypeOf(...).Comparable()`; keep active connection proxies on `autoCloseProxyAdapter`).
- **Drain pools non-blockingly in Finalizers**: Drain unclosed channels with a `select { ... default: return }` loop inside `SetFinalizer` callbacks so the global finalizer goroutine never blocks.

## Desktop WebSocket & Vendored Plugin Parity

- **Cancel read loops paired with write-only server streams**: Every `SplitStream` reader against Mihomo's write-only WebSocket endpoints (`/logs`, `/traffic`, `/memory`, `/connections`) must select on a `oneshot` cancellation signal triggered immediately by `disconnect()`, `clear_all_ws_connections()`, and `WindowManager::destroy_main_window()`.
- **Clean up JS `Channel` callbacks on close and failed `invoke`**: Clear listeners and invoke `channel.cleanupCallback?.()` inside both `close()` `finally` and failed `invoke` `catch`.
- **Keep vendored multi-entry artifacts in sync**: Any edit to `clash-verge-rev/vendor/tauri-plugin-mihomo/guest-js/index.ts` must synchronize every entry declared in `package.json` (`dist-js/index.js`, `dist-js/index.cjs`, and `dist-js/index.d.ts`).
- **Bound frontend subscription & persistence retention**: Evict superseded SWR `$sub$` cache keys on `refresh()`, clear internal `buffer`/`pendingRaw` references in `cleanup()`, and skip redundant IndexedDB writes when array references are unchanged.

## Android Lifecycle & Native TUN FD Ownership

- **Use cancellable coroutine bridges for UI components**: Wrap `ActivityResultRegistry` and dialog flows in `suspendCancellableCoroutine` with `invokeOnCancellation` cleanup (`launcher.unregister()` / `dialog.dismiss()`).
- **Idempotent receiver & service cleanup**: Store registered `BroadcastReceiver`s on Activity fields and unregister safely (`runCatching`) in both `onDestroy()` (before `super.onDestroy()`) and `finally`; guard `unbindService` with a `serviceBound` flag.
- **Never pin UI trees in application-scoped coroutines**: Pre-format strings, wrap background `withClash` work in `Remote.service.withTemporaryBind`, and access `Activity`/`Design` only via `WeakReference` + `!isDestroyed && !isFinishing` inside `scheduleCriticalWork`.
- **Enforce single-owner TUN FD cleanup**: `startTun` owns the detached TUN FD on entry, closes it once on every failure path (`tun.Start` and `sing_tun.New` pre-attachment errors), and surfaces failures to Kotlin via `IllegalStateException` in JNI `main.c` without double-closing in `TunService`.
