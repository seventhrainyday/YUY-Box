/*
 * YUY-Box Mihomo JNI shim.
 *
 * Compiled together with the Go package (package main, -buildmode=c-shared):
 * Go exports GoMihomoStart/GoMihomoStop/GoMihomoVersion, cgo generates
 * _cgo_export.h, and this file defines the three JNI entry points expected by
 * Kotlin:
 *
 *   com.yuybox.app.engine.mihomo.MihomoNative.start(String, int, String, String, String, long): String?
 *   com.yuybox.app.engine.mihomo.MihomoNative.stop(): String?
 *   com.yuybox.app.engine.mihomo.MihomoNative.version(): String
 *
 * Kotlin object methods receive the singleton instance (jobject) as the second
 * argument; jclass and jobject are the same pointer type in JNI, so the
 * declarations below use jclass as specified by the engine contract.
 *
 * Strings returned by Go are malloc'ed (C.CString) and freed here with free().
 * start/stop return NULL (Java null) on success and a non-null message on error.
 */

#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "_cgo_export.h"

/* Only the @Keep class is held globally. The Kotlin bridge releases its host
 * on stop and fences late callbacks with a per-start epoch. JNIEnv is always
 * local to a call, including on Go worker threads attached by this shim. */
static JavaVM *owner_vm;
static jclass owner_class;
static jmethodID owner_lookup;
static jmethodID owner_report;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = NULL;
    (void)reserved;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "com/yuybox/app/engine/mihomo/MihomoNative");
    if (!cls) return JNI_ERR;
    owner_lookup = (*env)->GetStaticMethodID(env, cls, "ownerUid", "(JILjava/lang/String;ILjava/lang/String;I)I");
    if (!owner_lookup) return JNI_ERR;
    owner_report = (*env)->GetStaticMethodID(env, cls, "routeResult", "(JILjava/lang/String;Ljava/lang/String;IZ)V");
    if (!owner_report) return JNI_ERR;
    owner_class = (*env)->NewGlobalRef(env, cls);
    if (!owner_class) return JNI_ERR;
    owner_vm = vm;
    return JNI_VERSION_1_6;
}

static JNIEnv *owner_env(int *attached) {
    JNIEnv *env = NULL;
    if (!owner_vm) return NULL;
    jint status = (*owner_vm)->GetEnv(owner_vm, (void **)&env, JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if ((*owner_vm)->AttachCurrentThread(owner_vm, (void *)&env, NULL) != JNI_OK) return NULL;
        *attached = 1;
        return env;
    }
    return status == JNI_OK ? env : NULL;
}

static int finish_owner_call(JNIEnv *env, int attached, jstring first, jstring second) {
    int failed = (*env)->ExceptionCheck(env);
    if (failed) (*env)->ExceptionClear(env);
    if (first) (*env)->DeleteLocalRef(env, first);
    if (second) (*env)->DeleteLocalRef(env, second);
    if (attached) (*owner_vm)->DetachCurrentThread(owner_vm);
    return failed;
}

int lookupUid(long long epoch, int protocol, char *src, int sport, char *dst, int dport) {
    int attached = 0;
    JNIEnv *env = owner_env(&attached);
    if (!env) return -1;
    jstring s = (*env)->NewStringUTF(env, src);
    jstring d = s ? (*env)->NewStringUTF(env, dst) : NULL;
    jint uid = d ? (*env)->CallStaticIntMethod(env, owner_class, owner_lookup,
                    (jlong)epoch, (jint)protocol, s, (jint)sport, d, (jint)dport) : -1;
    return finish_owner_call(env, attached, s, d) ? -1 : uid;
}

void reportRoute(long long epoch, int uid, char *rule, char *outbound, int failure, int domain) {
    int attached = 0;
    JNIEnv *env = owner_env(&attached);
    if (!env) return;
    jstring name = (*env)->NewStringUTF(env, rule);
    jstring tag = name ? (*env)->NewStringUTF(env, outbound) : NULL;
    if (tag) (*env)->CallStaticVoidMethod(env, owner_class, owner_report, (jlong)epoch, (jint)uid, name, tag, (jint)failure, (jboolean)domain);
    finish_owner_call(env, attached, name, tag);
}

static char *copy_jstring(JNIEnv *env, jstring value, int *pending_exception) {
    const char *chars;
    char *copy;
    size_t len;

    if (value == NULL) {
        return NULL;
    }
    chars = (*env)->GetStringUTFChars(env, value, NULL);
    if (chars == NULL) {
        *pending_exception = 1;
        return NULL;
    }
    len = strlen(chars);
    copy = (char *)malloc(len + 1);
    if (copy != NULL) {
        memcpy(copy, chars, len);
        copy[len] = '\0';
    }
    (*env)->ReleaseStringUTFChars(env, value, chars);
    return copy;
}

JNIEXPORT jstring JNICALL
Java_com_yuybox_app_engine_mihomo_MihomoNative_start(
    JNIEnv *env, jclass clazz, jstring configYaml, jint tunFd,
    jstring homeDir, jstring controllerAddr, jstring secret, jlong epoch) {
    char *config = NULL;
    char *home = NULL;
    char *addr = NULL;
    char *sec = NULL;
    char *err = NULL;
    jstring result = NULL;
    int pending_exception = 0;

    (void)clazz;

    if (configYaml == NULL || homeDir == NULL || controllerAddr == NULL || secret == NULL) {
        return (*env)->NewStringUTF(env, "invalid argument: null string");
    }

    config = copy_jstring(env, configYaml, &pending_exception);
    home = copy_jstring(env, homeDir, &pending_exception);
    addr = copy_jstring(env, controllerAddr, &pending_exception);
    sec = copy_jstring(env, secret, &pending_exception);

    if (pending_exception || config == NULL || home == NULL || addr == NULL || sec == NULL) {
        if (!pending_exception) {
            result = (*env)->NewStringUTF(env, "out of memory while copying string arguments");
        }
        goto cleanup;
    }

    err = GoMihomoStart(config, (int)tunFd, home, addr, sec, (long long)epoch);
    if (err != NULL) {
        result = (*env)->NewStringUTF(env, err);
        free(err);
    }

cleanup:
    free(config);
    free(home);
    free(addr);
    free(sec);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_yuybox_app_engine_mihomo_MihomoNative_stop(JNIEnv *env, jclass clazz) {
    char *err;
    jstring result = NULL;

    (void)clazz;

    err = GoMihomoStop();
    if (err != NULL) {
        result = (*env)->NewStringUTF(env, err);
        free(err);
    }
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_yuybox_app_engine_mihomo_MihomoNative_version(JNIEnv *env, jclass clazz) {
    char *version;
    jstring result = NULL;

    (void)clazz;

    version = GoMihomoVersion();
    if (version != NULL) {
        result = (*env)->NewStringUTF(env, version);
        free(version);
    }
    return result;
}
