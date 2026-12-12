package delegate

import (
	"errors"
	"fmt"
	"strings"
	"sync/atomic"
	"syscall"

	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/log"

	"cfa/native/app"
	"cfa/native/platform"

	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/constant"
)

var errBlocked = errors.New("blocked")

var healthCheckNotifyFunc atomic.Pointer[func(groupName string)]

var recordProxyConnectivityTestFunc atomic.Pointer[func(proxyName string, delay int, timeoutMs int)]

var recordProxyConnectivityTestAsyncFunc atomic.Pointer[func(proxyName string, delay int, timeoutMs int)]

func SetRecordProxyConnectivityTestFunc(fn func(proxyName string, delay int, timeoutMs int)) {
	if fn == nil {
		recordProxyConnectivityTestFunc.Store(nil)
		return
	}
	recordProxyConnectivityTestFunc.Store(&fn)
}

func SetRecordProxyConnectivityTestAsyncFunc(fn func(proxyName string, delay int, timeoutMs int)) {
	if fn == nil {
		recordProxyConnectivityTestAsyncFunc.Store(nil)
		return
	}
	recordProxyConnectivityTestAsyncFunc.Store(&fn)
}

// RecordProxyConnectivityTest 由 mihomo Proxy.URLTest 统一回调，记录测速联通次数。
func RecordProxyConnectivityTest(proxyName string, delay int, timeoutMs int) {
	if fnPtr := recordProxyConnectivityTestFunc.Load(); fnPtr != nil && *fnPtr != nil {
		(*fnPtr)(proxyName, delay, timeoutMs)
	}
}

// RecordProxyConnectivityTestAsync 在失败/后台探测路径异步入队，不阻塞在磁盘 fsync 上。
func RecordProxyConnectivityTestAsync(proxyName string, delay int, timeoutMs int) {
	if fnPtr := recordProxyConnectivityTestAsyncFunc.Load(); fnPtr != nil && *fnPtr != nil {
		(*fnPtr)(proxyName, delay, timeoutMs)
		return
	}
	RecordProxyConnectivityTest(proxyName, delay, timeoutMs)
}

func SetHealthCheckNotifyFunc(fn func(groupName string)) {
	if fn == nil {
		healthCheckNotifyFunc.Store(nil)
		return
	}
	healthCheckNotifyFunc.Store(&fn)
}

func NotifyHealthCheckTriggered(groupName string) {
	if fnPtr := healthCheckNotifyFunc.Load(); fnPtr != nil && *fnPtr != nil {
		(*fnPtr)(groupName)
	}
}

func Init(home, versionName, gitVersion string, platformVersion int) {
	log.Infoln("Init core, home: %s, versionName: %s, gitVersion: %s, platformVersion: %d", home, versionName, gitVersion, platformVersion)
	constant.SetHomeDir(home)
	// gitVersion = ${CURRENT_BRANCH}_${COMMIT_HASH}_${COMPILE_TIME}
	if versions := strings.Split(gitVersion, "_"); len(versions) == 3 {
		constant.Version = fmt.Sprintf("%s-%s-CMFA-%s", strings.ToLower(versions[0]), versions[1], strings.ToLower(versionName))
		constant.BuildTime = versions[2]
	} else {
		constant.Version = gitVersion
	}
	constant.Version = strings.ToLower(constant.Version)
	app.ApplyVersionName(versionName)
	app.ApplyPlatformVersion(platformVersion)

	process.DefaultPackageNameResolver = func(metadata *constant.Metadata) (string, error) {
		src, dst := metadata.RawSrcAddr, metadata.RawDstAddr

		if src == nil || dst == nil {
			return "", process.ErrInvalidNetwork
		}

		uid := app.QuerySocketUid(metadata.RawSrcAddr, metadata.RawDstAddr)
		pkg := app.QueryAppByUid(uid)

		log.Debugln("[PKG] %s --> %s by %d[%s]", metadata.SourceAddress(), metadata.RemoteAddress(), uid, pkg)

		return pkg, nil
	}

	dialer.DefaultSocketHook = func(network, address string, conn syscall.RawConn) error {
		if platform.ShouldBlockConnection() {
			return errBlocked
		}

		return conn.Control(func(fd uintptr) {
			app.MarkSocket(int(fd))
		})
	}
}
