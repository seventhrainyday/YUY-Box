// SPDX-License-Identifier: BSD-3-Clause
//
// YUY-Box Xray JNI shim.
//
// Kotlin contract (package com.yuybox.app.engine.xray):
//
//   object XrayNative {
//       init { System.loadLibrary("xray") }
//       external fun start(configJson: String, tunFd: Int, homeDir: String): String?
//       external fun stop(): String?
//       external fun version(): String
//       external fun queryStats(): String
//   }
//
//   start()/stop(): null = success, non-null = error message.
//   version(): Xray version such as "26.9.30".
//   queryStats(): {"<outboundTag>":{"uplink":<bytes>,"downlink":<bytes>}} or "{}".
//
// JNI entry points (Go //export symbols from main.go):
//   Java_com_yuybox_app_engine_xray_XrayNative_start
//   Java_com_yuybox_app_engine_xray_XrayNative_stop
//   Java_com_yuybox_app_engine_xray_XrayNative_version
//   Java_com_yuybox_app_engine_xray_XrayNative_queryStats
//
// Note: Kotlin `object` methods are instance methods, so the second JNI parameter is
// the XrayNative singleton (jobject), not a jclass. Both are opaque pointers with the
// same ABI; the parameter is ignored here.
//
// Memory: Go returns malloc()ed C strings via C.CString; every non-NULL result is
// freed with free() after NewStringUTF copies it into the JVM heap. Java strings are
// copied and their UTF chars released before calling into Go, so no JNI charset
// pointer or local reference outlives the call. Only the returned jstring is a new
// local reference; it is returned to the JVM and freed automatically on return to
// Java. No DeleteLocalRef is needed because no other local refs are created.

#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "_cgo_export.h"

// Copies a Java string to a NUL-terminated UTF-8 C string. The JNI UTF chars are
// released immediately after copying. Returns NULL for a NULL jstring or when
// GetStringUTFChars failed (an OutOfMemoryError may be pending; caller returns NULL
// so the pending Java exception propagates).
static char *copy_jstring_utf(JNIEnv *env, jstring value) {
    const char *chars;
    size_t length;
    char *copy;

    if (value == NULL) {
        return NULL;
    }
    chars = (*env)->GetStringUTFChars(env, value, NULL);
    if (chars == NULL) {
        return NULL;
    }
    length = strlen(chars);
    copy = (char *)malloc(length + 1);
    if (copy != NULL) {
        memcpy(copy, chars, length + 1);
    }
    (*env)->ReleaseStringUTFChars(env, value, chars);
    return copy;
}

// Converts a malloc()ed UTF-8 C string returned by Go into a Java String and frees
// it. Returns NULL unchanged (meaning success for start/stop).
static jstring take_jstring(JNIEnv *env, char *text) {
    jstring result;

    if (text == NULL) {
        return NULL;
    }
    result = (*env)->NewStringUTF(env, text);
    free(text);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_yuybox_app_engine_xray_XrayNative_start(JNIEnv *env, jclass clazz,
                                                 jstring configJson, jint tunFd,
                                                 jstring homeDir) {
    char *config = NULL;
    char *home = NULL;
    char *error = NULL;

    (void)clazz;

    if (configJson == NULL) {
        return (*env)->NewStringUTF(env, "xray: configJson is null");
    }
    config = copy_jstring_utf(env, configJson);
    if (config == NULL) {
        // OutOfMemoryError is pending; NULL lets the JVM throw it instead of
        // reporting a successful start.
        return NULL;
    }
    if (homeDir != NULL) {
        home = copy_jstring_utf(env, homeDir);
        if (home == NULL) {
            free(config);
            return NULL;
        }
    }
    error = goXrayStart(config, (int)tunFd, home);
    free(config);
    free(home);
    return take_jstring(env, error);
}

JNIEXPORT jstring JNICALL
Java_com_yuybox_app_engine_xray_XrayNative_stop(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return take_jstring(env, goXrayStop());
}

JNIEXPORT jstring JNICALL
Java_com_yuybox_app_engine_xray_XrayNative_version(JNIEnv *env, jclass clazz) {
    char *version;

    (void)clazz;
    version = goXrayVersion();
    if (version == NULL) {
        return (*env)->NewStringUTF(env, "");
    }
    return take_jstring(env, version);
}

JNIEXPORT jstring JNICALL
Java_com_yuybox_app_engine_xray_XrayNative_queryStats(JNIEnv *env, jclass clazz) {
    char *stats;

    (void)clazz;
    stats = goXrayQueryStats();
    if (stats == NULL) {
        return (*env)->NewStringUTF(env, "{}");
    }
    return take_jstring(env, stats);
}
