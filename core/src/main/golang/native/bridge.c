#include "bridge.h"
#include "trace.h"

void (*mark_socket_func)(void *tun_interface, int fd);

int (*query_socket_uid_func)(void *tun_interface, int protocol,
                             int src_v6, uint64_t src_hi, uint64_t src_lo, int src_port,
                             int dst_v6, uint64_t dst_hi, uint64_t dst_lo, int dst_port);

void (*complete_func)(void *completable, const char *exception);

void (*complete_string_func)(void *completable, const char *result, const char *exception);

void (*fetch_report_func)(void *fetch_callback, const char *status_json);

void (*fetch_complete_func)(void *fetch_callback, const char *error);

int (*logcat_received_func)(void *logcat_interface, const char *payload);

void (*health_check_triggered_func)(void *health_check_callback, const char *group_name);

int (*open_content_func)(const char *url, char *error, int error_length);

void (*release_object_func)(void *obj);

void mark_socket(void *interface, int fd) {
    TRACE_METHOD();

    mark_socket_func(interface, fd);
}

int query_socket_uid(void *interface, int protocol,
                     int src_v6, uint64_t src_hi, uint64_t src_lo, int src_port,
                     int dst_v6, uint64_t dst_hi, uint64_t dst_lo, int dst_port) {
    TRACE_METHOD();

    return query_socket_uid_func(interface, protocol,
                                 src_v6, src_hi, src_lo, src_port,
                                 dst_v6, dst_hi, dst_lo, dst_port);
}

void complete(void *obj, char *error) {
    TRACE_METHOD();

    complete_func(obj, error);

    free(error);
}

void complete_string(void *obj, char *result, char *error) {
    TRACE_METHOD();

    complete_string_func(obj, result, error);

    free(result);
    free(error);
}

void fetch_complete(void *fetch_callback, char *exception) {
    TRACE_METHOD();

    fetch_complete_func(fetch_callback, exception);

    free(exception);
}

void fetch_report(void *fetch_callback, char *json_status) {
    TRACE_METHOD();

    fetch_report_func(fetch_callback, json_status);

    free(json_status);
}

int logcat_received(void *logcat_interface, char *payload) {
    TRACE_METHOD();

    int result = logcat_received_func(logcat_interface, payload);

    free(payload);

    return result;
}

void health_check_triggered(void *health_check_callback, char *group_name) {
    TRACE_METHOD();

    health_check_triggered_func(health_check_callback, group_name);

    free(group_name);
}

int open_content(char *url, char *error, int error_length) {
    TRACE_METHOD();

    int result = open_content_func(url, error, error_length);

    free(url);

    return result;
}

void release_object(void *obj) {
    TRACE_METHOD();

    release_object_func(obj);
}

void log_info(char *msg) {
    __android_log_write(ANDROID_LOG_INFO, TAG, msg);

    free(msg);
}

void log_error(char *msg) {
    __android_log_write(ANDROID_LOG_ERROR, TAG, msg);

    free(msg);
}

void log_warn(char *msg) {
    __android_log_write(ANDROID_LOG_WARN, TAG, msg);

    free(msg);
}

void log_debug(char *msg) {
    __android_log_write(ANDROID_LOG_DEBUG, TAG, msg);

    free(msg);
}

void log_verbose(char *msg) {
    __android_log_write(ANDROID_LOG_VERBOSE, TAG, msg);

    free(msg);
}
