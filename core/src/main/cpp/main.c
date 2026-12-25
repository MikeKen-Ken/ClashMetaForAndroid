#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>

#include "bridge_helper.h"
#include "libclash.h"
#include "jni_helper.h"
#include "trace.h"

#include "version.h" // 添加当前编译core版本号变量


JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeInit(JNIEnv *env, jobject thiz,
                                                          jstring home,
                                                          jstring version_name, jint sdk_version) {
    TRACE_METHOD();

    scoped_string _home = get_string(home);
    scoped_string _version_name = get_string(version_name);
    char* _git_version = make_String(GIT_VERSION);

    coreInit(_home, _version_name, _git_version, sdk_version);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeSetDiagLogDir(JNIEnv *env, jobject thiz, jstring dir) {
    TRACE_METHOD();

    scoped_string _dir = get_string(dir);

    setDiagLogDir(_dir);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeReset(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    reset();
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeForceGc(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    forceGc();
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeSuspend(JNIEnv *env, jobject thiz,
                                                             jboolean suspended) {
    TRACE_METHOD();

    suspend((int) suspended);
}


JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryTunnelState(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    scoped_string response = queryTunnelState();

    return new_string(response);
}

JNIEXPORT jlong JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryTrafficNow(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    uint64_t upload = 0l, download = 0l;

    queryNow(&upload, &download);

    return (jlong) (down_scale_traffic(upload) << 32u | down_scale_traffic(download));
}

JNIEXPORT jlong JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryTrafficTotal(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    uint64_t upload = 0l, download = 0l;

    queryTotal(&upload, &download);

    return (jlong) (down_scale_traffic(upload) << 32u | down_scale_traffic(download));
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeNotifyNetworkChanged(JNIEnv *env, jobject thiz,
                                                                          jstring dns_list) {
    TRACE_METHOD();

    scoped_string _dns_list = get_string(dns_list);

    notifyNetworkChanged(_dns_list);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeNotifyDnsChanged(JNIEnv *env, jobject thiz,
                                                                      jstring dns_list) {
    TRACE_METHOD();

    scoped_string _dns_list = get_string(dns_list);

    notifyDnsChanged(_dns_list);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeNotifyTimeZoneChanged(JNIEnv *env, jobject thiz,
                                                                           jstring name, jint offset) {
    TRACE_METHOD();

    scoped_string _name = get_string(name);

    notifyTimeZoneChanged(_name, offset);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeNotifyInstalledAppChanged(JNIEnv *env,
                                                                               jobject thiz,
                                                                               jstring uid_list) {
    TRACE_METHOD();

    scoped_string _uid_list = get_string(uid_list);

    notifyInstalledAppsChanged(_uid_list);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeStartTun(JNIEnv *env, jobject thiz,
                                                              jint fd,
                                                              jstring stack,
                                                              jstring gateway,
                                                              jstring portal,
                                                              jstring dns,
                                                              jobject cb) {
    TRACE_METHOD();

    scoped_string _stack = get_string(stack);
    scoped_string _gateway = get_string(gateway);
    scoped_string _portal = get_string(portal);
    scoped_string _dns = get_string(dns);
    jobject _interface = new_global(cb);

    if (startTun(fd, _stack, _gateway, _portal, _dns, _interface) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, "ClashMetaForAndroid", "startTun failed");
        jclass exc = find_class("java/lang/IllegalStateException");
        if (exc != NULL) {
            (*env)->ThrowNew(env, exc, "startTun failed");
            (*env)->DeleteLocalRef(env, exc);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeStopTun(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    stopTun();
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeStartHttp(JNIEnv *env, jobject thiz,
                                                               jstring listen_at) {
    TRACE_METHOD();

    scoped_string _listen_at = get_string(listen_at);

    scoped_string listened = startHttp(_listen_at);

    if (listened == NULL)
        return NULL;

    return new_string(listened);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeStopHttp(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    stopHttp();
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryGroupNames(JNIEnv *env, jobject thiz,
                                                                     jboolean exclude_not_selectable) {
    TRACE_METHOD();

    scoped_string response = queryGroupNames((int) exclude_not_selectable);

    return new_string(response);
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryGroup(JNIEnv *env, jobject thiz,
                                                                jstring name, jstring mode) {
    TRACE_METHOD();

    scoped_string _name = get_string(name);
    scoped_string _mode = get_string(mode);

    scoped_string response = queryGroup(_name, _mode);

    if (response == NULL)
        return NULL;

    return new_string(response);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeHealthCheck(JNIEnv *env, jobject thiz,
                                                                 jobject completable,
                                                                 jstring name) {
    TRACE_METHOD();

    jobject _completable = new_global(completable);
    scoped_string _name = get_string(name);

    healthCheck(_completable, _name);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeHealthCheckAll(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    healthCheckAll();
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeSetHealthCheckWorkerLimit(JNIEnv *env, jobject thiz,
                                                                             jint limit) {
    TRACE_METHOD();

    setHealthCheckWorkerLimit((int) limit);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeHealthCheckWithTimeout(JNIEnv *env, jobject thiz,
                                                                            jobject completable,
                                                                            jstring name,
                                                                            jint timeoutMs,
                                                                            jint concurrency) {
    TRACE_METHOD();

    jobject _completable = new_global(completable);
    scoped_string _name = get_string(name);

    healthCheckWithTimeout(_completable, _name, (int) timeoutMs, (int) concurrency);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeHealthCheckProxy(JNIEnv *env, jobject thiz,
                                                                      jobject completable,
                                                                      jstring group,
                                                                      jstring proxy,
                                                                      jint timeoutMs) {
    TRACE_METHOD();

    jobject _completable = new_global(completable);
    scoped_string _group = get_string(group);
    scoped_string _proxy = get_string(proxy);

    healthCheckProxy(_completable, _group, _proxy, (int) timeoutMs);
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativePatchSelector(JNIEnv *env, jobject thiz,
                                                                   jstring selector, jstring name) {
    TRACE_METHOD();

    scoped_string _selector = get_string(selector);
    scoped_string _name = get_string(name);

    return (jboolean) patchSelector(_selector, _name);
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativePatchRuntimeLogLevel(JNIEnv *env, jobject thiz,
                                                                         jstring level) {
    TRACE_METHOD();

    scoped_string _level = get_string(level);

    return (jboolean) patchRuntimeLogLevel(_level);
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativePatchRuntimeFindProcessMode(JNIEnv *env, jobject thiz,
                                                                                 jstring mode) {
    TRACE_METHOD();

    scoped_string _mode = get_string(mode);

    return (jboolean) patchRuntimeFindProcessMode(_mode);
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativePatchConnectivityJson(JNIEnv *env, jobject thiz,
                                                                            jstring jsonPayload) {
    TRACE_METHOD();

    scoped_string _json = get_string(jsonPayload);

    return (jboolean) patchConnectivityJson(_json);
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeClearManualSelectionForGroup(JNIEnv *env,
                                                                                   jobject thiz,
                                                                                   jstring group) {
    TRACE_METHOD();

    scoped_string _group = get_string(group);

    return (jboolean) clearManualSelectionForGroup(_group);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeLoad(JNIEnv *env, jobject thiz,
                                                          jobject completable, jstring path) {
    TRACE_METHOD();

    jobject _completable = new_global(completable);
    scoped_string _path = get_string(path);

    load(_completable, _path);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeLoadWithManualConnectivityOrder(
        JNIEnv *env, jobject thiz, jobject completable, jstring path) {
    TRACE_METHOD();

    jobject _completable = new_global(completable);
    scoped_string _path = get_string(path);

    loadWithManualConnectivityOrder(_completable, _path);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeFetchAndValid(JNIEnv *env, jobject thiz,
                                                                   jobject callback,
                                                                   jstring path,
                                                                   jstring url, jboolean force) {
    TRACE_METHOD();

    jobject _completable = new_global(callback);
    scoped_string _path = get_string(path);
    scoped_string _url = get_string(url);

    fetchAndValid(_completable, _path, _url, force);
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryProviders(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    scoped_string response = queryProviders();

    return new_string(response);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeUpdateProvider(JNIEnv *env, jobject thiz,
                                                                    jobject completable,
                                                                    jstring type,
                                                                    jstring name) {
    TRACE_METHOD();

    jobject _completable = new_global(completable);
    scoped_string _type = get_string(type);
    scoped_string _name = get_string(name);

    updateProvider(_completable, _type, _name);
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeReadOverride(JNIEnv *env, jobject thiz,
                                                                  jint slot) {
    TRACE_METHOD();

    scoped_string response = readOverride(slot);

    return new_string(response);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeWriteOverride(JNIEnv *env, jobject thiz,
                                                                   jint slot,
                                                                   jstring content) {
    TRACE_METHOD();

    scoped_string _content = get_string(content);

    writeOverride(slot, _content);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeClearOverride(JNIEnv *env, jobject thiz,
                                                                   jint slot) {
    TRACE_METHOD();

    clearOverride(slot);
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryConfiguration(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    scoped_string response = queryConfiguration();

    return new_string(response);
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryRuntimeYamlByProfile(JNIEnv *env, jobject thiz,
                                                                                jstring profile_path) {
    TRACE_METHOD();

    scoped_string _profile_path = get_string(profile_path);
    scoped_string response = queryRuntimeYamlByProfile(_profile_path);

    return new_string(response);
}

JNIEXPORT jint JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryActiveConnectionCount(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    return (jint) queryActiveConnectionCount();
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryConnections(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    scoped_string response = queryConnections();

    return new_string(response);
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryConnectionsSince(JNIEnv *env, jobject thiz,
                                                                           jlong since_recent_seq,
                                                                           jboolean include_active) {
    TRACE_METHOD();

    scoped_string response = queryConnectionsSince((uint64_t) since_recent_seq, (int) include_active);

    return new_string(response);
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeCloseConnection(JNIEnv *env, jobject thiz,
                                                                      jstring id) {
    TRACE_METHOD();

    scoped_string _id = get_string(id);

    return (jboolean) closeConnection(_id);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeCloseAllConnections(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    closeAllConnectionsExported();
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeCloseConnectionsExcludingDirect(JNIEnv *env,
                                                                                    jobject thiz) {
    TRACE_METHOD();

    closeConnectionsExcludingDirectExported();
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeCloseConnectionsUsingProxyGroup(JNIEnv *env,
                                                                                     jobject thiz,
                                                                                     jstring group) {
    TRACE_METHOD();

    scoped_string _group = get_string(group);

    closeConnectionsUsingProxyGroupExported(_group);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeCloseLanConnections(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    closeLanConnectionsExported();
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeFlushFakeIpCache(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    char *err = flushFakeIPCache();
    if (err == NULL) {
        return NULL;
    }

    jstring result = new_string(err);
    free(err);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeClearProxyConnectivityStats(JNIEnv *env, jobject thiz,
                                                                                 jstring reset_watermarks) {
    TRACE_METHOD();

    scoped_string _reset_watermarks = get_string(reset_watermarks);
    return clearProxyConnectivityStats(_reset_watermarks) != 0;
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeClearProxyConnectivityStatsFor(JNIEnv *env, jobject thiz,
                                                                                     jstring name,
                                                                                     jstring reset_watermarks) {
    TRACE_METHOD();

    scoped_string _name = get_string(name);
    scoped_string _reset_watermarks = get_string(reset_watermarks);
    return clearProxyConnectivityStatsFor(_name, _reset_watermarks) != 0;
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeQueryProxyConnectivityStats(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    scoped_string response = queryProxyConnectivityStats();

    return new_string(response);
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeExportProxyConnectivityStats(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    scoped_string response = exportProxyConnectivityStats();
    return new_string(response);
}

JNIEXPORT jboolean JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeReplaceProxyConnectivityStats(JNIEnv *env, jobject thiz,
                                                                                   jstring raw) {
    TRACE_METHOD();

    scoped_string _raw = get_string(raw);
    return replaceProxyConnectivityStats(_raw) != 0;
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeMergeProxyConnectivityStats(JNIEnv *env, jobject thiz,
                                                                                 jstring previous_others,
                                                                                 jstring remote_others,
                                                                                 jstring reset_watermarks) {
    TRACE_METHOD();

    scoped_string _previous_others = get_string(previous_others);
    scoped_string _remote_others = get_string(remote_others);
    scoped_string _reset_watermarks = get_string(reset_watermarks);
    scoped_string response = mergeProxyConnectivityStats(_previous_others, _remote_others,
                                                          _reset_watermarks);
    return new_string(response);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeSubscribeLogcat(JNIEnv *env, jobject thiz,
                                                                     jobject callback) {
    TRACE_METHOD();

    jobject _callback = new_global(callback);

    subscribeLogcat(_callback);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeUnsubscribeLogcat(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    unsubscribeLogcat();
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeSubscribeHealthCheck(JNIEnv *env, jobject thiz,
                                                                           jobject callback) {
    TRACE_METHOD();

    jobject _callback = new_global(callback);

    subscribeHealthCheck(_callback);
}

JNIEXPORT void JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeUnsubscribeHealthCheck(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();

    unsubscribeHealthCheck();
}


static jmethodID m_tun_interface_mark_socket;
static jmethodID m_tun_interface_query_socket_uid;
static jmethodID m_completable_complete;
static jmethodID m_completable_complete_exceptionally;
static jmethodID m_logcat_interface_received;
static jmethodID m_health_check_callback_on_triggered;
static jmethodID m_clash_exception;
static jmethodID m_fetch_callback_report;
static jmethodID m_fetch_callback_complete;
static jmethodID m_open;
static jmethodID m_get_message;
static jclass c_clash_exception;
static jclass c_content;
static jobject o_unit;

static void call_tun_interface_mark_socket_impl(void *tun_interface, int fd) {
    TRACE_METHOD();

    ATTACH_JNI();

    (*env)->CallVoidMethod(env, (jobject) tun_interface,
                           (jmethodID) m_tun_interface_mark_socket,
                           (jint) fd);
    jni_catch_exception(env);
}

static int call_tun_interface_query_socket_uid_impl(void *tun_interface, int protocol,
                                                    int src_v6, uint64_t src_hi, uint64_t src_lo, int src_port,
                                                    int dst_v6, uint64_t dst_hi, uint64_t dst_lo, int dst_port) {
    TRACE_METHOD();

    ATTACH_JNI();

    int uid = (*env)->CallIntMethod(env, (jobject) tun_interface,
                                    (jmethodID) m_tun_interface_query_socket_uid,
                                    (jint) protocol,
                                    (jboolean) (src_v6 != 0 ? JNI_TRUE : JNI_FALSE),
                                    (jlong) src_hi,
                                    (jlong) src_lo,
                                    (jint) src_port,
                                    (jboolean) (dst_v6 != 0 ? JNI_TRUE : JNI_FALSE),
                                    (jlong) dst_hi,
                                    (jlong) dst_lo,
                                    (jint) dst_port);
    if (jni_catch_exception(env)) {
        return -1;
    }
    return uid;
}

static void complete_completable_exceptionally(JNIEnv *env, jobject completable,
                                               const char *exception) {
    jstring jmsg = new_string(exception);
    if (jni_catch_exception(env)) {
        if (jmsg != NULL) (*env)->DeleteLocalRef(env, jmsg);
        jmsg = NULL;
    }
    jthrowable _exception = (jthrowable)
            (*env)->NewObject(env,
                              (jclass) c_clash_exception,
                              (jmethodID) m_clash_exception,
                              jmsg
            );
    if (jni_catch_exception(env)) {
        if (_exception != NULL) (*env)->DeleteLocalRef(env, _exception);
        _exception = NULL;
    }
    if (_exception != NULL) {
        (*env)->CallBooleanMethod(env,
                                  completable,
                                  (jmethodID) m_completable_complete_exceptionally,
                                  (jobject) _exception);
        jni_catch_exception(env);
        (*env)->DeleteLocalRef(env, _exception);
    }
    if (jmsg != NULL) (*env)->DeleteLocalRef(env, jmsg);
}

static void call_completable_complete_impl(void *completable, const char *exception) {
    TRACE_METHOD();

    ATTACH_JNI();

    if (exception == NULL) {
        (*env)->CallBooleanMethod(env,
                                  (jobject) completable,
                                  (jmethodID) m_completable_complete,
                                  (jobject) o_unit);
        jni_catch_exception(env);
    } else {
        complete_completable_exceptionally(env, (jobject) completable, exception);
    }
}

static void call_completable_complete_string_impl(void *completable, const char *result,
                                                  const char *exception) {
    TRACE_METHOD();

    ATTACH_JNI();

    if (exception == NULL) {
        jstring jresult = new_string(result);
        if (jni_catch_exception(env)) {
            if (jresult != NULL) (*env)->DeleteLocalRef(env, jresult);
            return;
        }
        if (jresult != NULL || result == NULL) {
            (*env)->CallBooleanMethod(env,
                                      (jobject) completable,
                                      (jmethodID) m_completable_complete,
                                      (jobject) jresult);
            jni_catch_exception(env);
        }
        if (jresult != NULL) (*env)->DeleteLocalRef(env, jresult);
    } else {
        complete_completable_exceptionally(env, (jobject) completable, exception);
    }
}

static void call_fetch_callback_report_impl(void *fetch_callback, const char *status_json) {
    TRACE_METHOD();

    ATTACH_JNI();

    jstring _status_json = new_string(status_json);
    if (jni_catch_exception(env)) {
        if (_status_json != NULL) (*env)->DeleteLocalRef(env, _status_json);
        return;
    }
    if (_status_json != NULL) {
        (*env)->CallVoidMethod(env,
                               (jobject) fetch_callback,
                               (jmethodID) m_fetch_callback_report,
                               _status_json);
        jni_catch_exception(env);
        (*env)->DeleteLocalRef(env, _status_json);
    }
}

static void call_fetch_callback_complete_impl(void *fetch_callback, const char *error) {
    TRACE_METHOD();

    ATTACH_JNI();

    jstring _error = NULL;

    if (error != NULL) {
        _error = new_string(error);
        if (jni_catch_exception(env)) {
            if (_error != NULL) (*env)->DeleteLocalRef(env, _error);
            return;
        }
        if (_error == NULL) {
            return;
        }
    }

    (*env)->CallVoidMethod(env,
                           (jobject) fetch_callback,
                           (jmethodID) m_fetch_callback_complete,
                           _error);
    jni_catch_exception(env);
    if (_error != NULL) (*env)->DeleteLocalRef(env, _error);
}

static int call_logcat_interface_received_impl(void *callback, const char *payload) {
    TRACE_METHOD();

    ATTACH_JNI();

    jstring jpayload = new_string(payload);
    if (jni_catch_exception(env) || jpayload == NULL) {
        if (jpayload != NULL) (*env)->DeleteLocalRef(env, jpayload);
        return 1;
    }
    (*env)->CallVoidMethod(env,
                           (jobject) callback,
                           (jmethodID) m_logcat_interface_received,
                           jpayload);
    if (jpayload != NULL) (*env)->DeleteLocalRef(env, jpayload);

    if (jni_catch_exception(env)) {
        return 1;
    }

    return 0;
}

static void call_health_check_callback_on_triggered_impl(void *callback, const char *group_name) {
    TRACE_METHOD();

    ATTACH_JNI();

    jstring jgroup = new_string(group_name);
    if (jni_catch_exception(env) || jgroup == NULL) {
        if (jgroup != NULL) (*env)->DeleteLocalRef(env, jgroup);
        return;
    }
    (*env)->CallVoidMethod(env,
                           (jobject) callback,
                           (jmethodID) m_health_check_callback_on_triggered,
                           jgroup);
    if (jgroup != NULL) (*env)->DeleteLocalRef(env, jgroup);

    jni_catch_exception(env);
}

static int open_content_impl(const char *url, char *error, int error_length) {
    TRACE_METHOD();

    ATTACH_JNI();

    jstring jurl = new_string(url);
    if (jni_catch_exception(env) || jurl == NULL) {
        if (jurl != NULL) (*env)->DeleteLocalRef(env, jurl);
        if (error != NULL && error_length > 0) {
            strncpy(error, "jni string allocation failed", error_length - 1);
            error[error_length - 1] = '\0';
        }
        return -1;
    }
    int fd = (*env)->CallStaticIntMethod(env, c_content, m_open, jurl);
    if (jurl != NULL) (*env)->DeleteLocalRef(env, jurl);

    if ((*env)->ExceptionCheck(env)) {
        jthrowable exception = (*env)->ExceptionOccurred(env);

        (*env)->ExceptionClear(env);

        jstring message = (jstring) (*env)->CallObjectMethod(
                env,
                (jthrowable) exception,
                (jmethodID) m_get_message
        );
        if (jni_catch_exception(env)) {
            if (message != NULL) (*env)->DeleteLocalRef(env, message);
            message = NULL;
        }

        if (error != NULL && error_length > 0) {
            if (message == NULL) {
                strncpy(error, "unknown", error_length - 1);
            } else {
                scoped_string _message = get_string(message);

                strncpy(error, _message != NULL ? _message : "unknown", error_length - 1);
            }
            error[error_length - 1] = '\0';
        }

        if (message != NULL) (*env)->DeleteLocalRef(env, message);
        if (exception != NULL) (*env)->DeleteLocalRef(env, exception);

        return -1;
    }

    if (fd < 0 && error != NULL && error_length > 0 && error[0] == '\0') {
        strncpy(error, "open content returned invalid fd", error_length - 1);
        error[error_length - 1] = '\0';
    }

    return fd;
}

static void release_jni_object_impl(void *obj) {
    TRACE_METHOD();

    ATTACH_JNI();

    del_global((jobject) obj);
}

JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM *vm, void *reserved) {
    TRACE_METHOD();

    JNIEnv *env = NULL;

    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK)
        return JNI_ERR;

    initialize_jni(vm, env);

    jclass c_tun_interface = find_class("com/github/kr328/clash/core/bridge/TunInterface");
    jclass c_completable = find_class("kotlinx/coroutines/CompletableDeferred");
    jclass c_fetch_callback = find_class("com/github/kr328/clash/core/bridge/FetchCallback");
    jclass c_logcat_interface = find_class("com/github/kr328/clash/core/bridge/LogcatInterface");
    jclass _c_clash_exception = find_class("com/github/kr328/clash/core/bridge/ClashException");
    jclass _c_content = find_class("com/github/kr328/clash/core/bridge/Content");
    jclass c_throwable = find_class("java/lang/Throwable");
    jclass c_unit = find_class("kotlin/Unit");

    m_tun_interface_mark_socket = find_method(c_tun_interface, "markSocket",
                                              "(I)V");
    m_tun_interface_query_socket_uid = find_method(c_tun_interface, "querySocketUid",
                                                   "(IZJJIZJJI)I");
    m_completable_complete = find_method(c_completable, "complete",
                                         "(Ljava/lang/Object;)Z");
    m_fetch_callback_report = find_method(c_fetch_callback, "report",
                                          "(Ljava/lang/String;)V");
    m_fetch_callback_complete = find_method(c_fetch_callback, "complete",
                                            "(Ljava/lang/String;)V");
    m_completable_complete_exceptionally = find_method(c_completable, "completeExceptionally",
                                                       "(Ljava/lang/Throwable;)Z");
    m_logcat_interface_received = find_method(c_logcat_interface, "received",
                                              "(Ljava/lang/String;)V");
    jclass c_health_check_callback = find_class("com/github/kr328/clash/core/bridge/HealthCheckCallback");
    m_health_check_callback_on_triggered = find_method(c_health_check_callback, "onHealthCheckTriggered",
                                                        "(Ljava/lang/String;)V");
    m_clash_exception = find_method(_c_clash_exception, "<init>",
                                    "(Ljava/lang/String;)V");
    m_get_message = find_method(c_throwable, "getMessage",
                                "()Ljava/lang/String;");
    m_open = (*env)->GetStaticMethodID(env, _c_content, "open",
                                       "(Ljava/lang/String;)I");

    o_unit = (*env)->GetStaticObjectField(env, c_unit,
                                          (*env)->GetStaticFieldID(env, c_unit, "INSTANCE",
                                                                   "Lkotlin/Unit;"));

    c_clash_exception = (jclass) new_global(_c_clash_exception);
    c_content = (jclass) new_global(_c_content);
    o_unit = new_global(o_unit);

    mark_socket_func = &call_tun_interface_mark_socket_impl;
    query_socket_uid_func = &call_tun_interface_query_socket_uid_impl;
    complete_func = &call_completable_complete_impl;
    complete_string_func = &call_completable_complete_string_impl;
    fetch_report_func = &call_fetch_callback_report_impl;
    fetch_complete_func = &call_fetch_callback_complete_impl;
    logcat_received_func = &call_logcat_interface_received_impl;
    health_check_triggered_func = &call_health_check_callback_on_triggered_impl;
    open_content_func = &open_content_impl;
    release_object_func = &release_jni_object_impl;

    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL
Java_com_github_kr328_clash_core_bridge_Bridge_nativeCoreVersion(JNIEnv *env, jobject thiz) {
    TRACE_METHOD();
    
    char* Version = make_String(GIT_VERSION);

    return new_string(Version);
}
