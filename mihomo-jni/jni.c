/*
 * YUY-Box Mihomo JNI shim.
 *
 * Compiled together with the Go package (package main, -buildmode=c-shared):
 * Go exports GoMihomoStart/GoMihomoStop/GoMihomoVersion, cgo generates
 * _cgo_export.h, and this file defines the three JNI entry points expected by
 * Kotlin:
 *
 *   com.yuybox.app.engine.mihomo.MihomoNative.start(String, int, String, String, String): String?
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
    jstring homeDir, jstring controllerAddr, jstring secret) {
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

    err = GoMihomoStart(config, (int)tunFd, home, addr, sec);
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
