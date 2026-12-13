#include "jni_helper.h"

#include <malloc.h>
#include <pthread.h>
#include <string.h>

static JavaVM *global_vm;
static pthread_key_t jni_detach_key;
static int jni_detach_key_ready;

static jclass c_string;
static jmethodID m_new_string;
static jmethodID m_get_bytes;

static void jni_thread_destructor(void *value) {
    if (value == NULL) {
        return;
    }

    JavaVM *vm = global_vm;
    if (vm != NULL) {
        (*vm)->DetachCurrentThread(vm);
    }
}

void initialize_jni(JavaVM *vm, JNIEnv *env) {
    global_vm = vm;
    if (pthread_key_create(&jni_detach_key, jni_thread_destructor) == 0) {
        jni_detach_key_ready = 1;
    }

    c_string = (jclass) new_global(find_class("java/lang/String"));
    m_new_string = find_method(c_string, "<init>", "([B)V");
    m_get_bytes = find_method(c_string, "getBytes", "()[B");
}

JavaVM *global_java_vm() {
    return global_vm;
}

char *jni_get_string(JNIEnv *env, jstring str) {
    if (str == NULL) {
        return NULL;
    }

    jbyteArray array = (*env)->CallObjectMethod(env, str, m_get_bytes);
    if (jni_catch_exception(env) || array == NULL) {
        if (array != NULL) {
            (*env)->DeleteLocalRef(env, array);
        }
        return NULL;
    }

    int length = (*env)->GetArrayLength(env, array);
    char *content = (char *) malloc(length + 1);
    if (content == NULL) {
        (*env)->DeleteLocalRef(env, array);
        return NULL;
    }

    (*env)->GetByteArrayRegion(env, array, 0, length, (jbyte *) content);
    (*env)->DeleteLocalRef(env, array);

    content[length] = 0;

    return content;
}

jstring jni_new_string(JNIEnv *env, const char *str) {
    if (str == NULL) {
        return NULL;
    }

    int length = (int) strlen(str);
    jbyteArray array = (*env)->NewByteArray(env, length);
    if (jni_catch_exception(env) || array == NULL) {
        if (array != NULL) {
            (*env)->DeleteLocalRef(env, array);
        }
        return NULL;
    }

    (*env)->SetByteArrayRegion(env, array, 0, length, (const jbyte *) str);

    jstring result = (jstring) (*env)->NewObject(env, c_string, m_new_string, array);
    (*env)->DeleteLocalRef(env, array);
    if (jni_catch_exception(env)) {
        if (result != NULL) {
            (*env)->DeleteLocalRef(env, result);
        }
        return NULL;
    }

    return result;
}

int jni_catch_exception(JNIEnv *env) {
    int result = (*env)->ExceptionCheck(env);

    if (result) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }

    return result;
}

void jni_attach_thread(struct _scoped_jni *jni) {
    JavaVM *vm = global_java_vm();

    if ((*vm)->GetEnv(vm, (void **) &jni->env, JNI_VERSION_1_6) == JNI_OK) {
        jni->require_release = 0;
        return;
    }

    if ((*vm)->AttachCurrentThreadAsDaemon(vm, &jni->env, NULL) != JNI_OK) {
        abort();
    }

    if (jni_detach_key_ready) {
        pthread_setspecific(jni_detach_key, (void *) 1);
    }

    jni->require_release = 1;
}

void jni_detach_thread(struct _scoped_jni *jni) {
    (void) jni;
}

void release_string(char **str) {
    free(*str);
}