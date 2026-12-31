// SPDX-License-Identifier: BSD-3-Clause
//
// YUY-Box Xray JNI shim.
//
// Kotlin contract (package com.yuybox.app.engine.xray):
//
//   object XrayNative {
//       init { System.loadLibrary("xray") }
//       external fun nativeStart(configJson: String, tunFd: Int, homeDir: String, generation: Long): String?
//       external fun nativeStop(): String?
//       external fun version(): String
//       external fun queryStats(): String
//   }
//
//   start()/stop(): null = success, non-null = error message.
//   version(): Xray version such as "26.12.22".
//   queryStats(): {"<outboundTag>":{"uplink":<bytes>,"downlink":<bytes>}} or "{}".
//
// JNI entry points (Go //export symbols from main.go):
//   Java_com_yuybox_app_engine_xray_XrayNative_nativeStart
//   Java_com_yuybox_app_engine_xray_XrayNative_nativeStop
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
// local reference. Native worker callbacks use a fresh JNI frame for each call.

#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "_cgo_export.h"

// Resolve in the app class loader at library load time. Never pin a service or
// JNIEnv globally. gVisor invokes us from arbitrary native threads.
static JavaVM *vm;
static jclass bridge;
static jmethodID lookup_uid, report_route;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *jvm, void *reserved) {
    JNIEnv *env;
    if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "com/yuybox/app/engine/xray/XrayNative");
    if (!cls) return JNI_ERR;
    lookup_uid = (*env)->GetStaticMethodID(env, cls, "lookupUid", "(JILjava/lang/String;ILjava/lang/String;I)I");
    if (!lookup_uid) return JNI_ERR;
    report_route = (*env)->GetStaticMethodID(env, cls, "reportRoute", "(JILjava/lang/String;Ljava/lang/String;Z)V");
    if (!report_route) return JNI_ERR;
    bridge = (*env)->NewGlobalRef(env, cls);
    if (!bridge) return JNI_ERR;
    vm = jvm;
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *jvm, void *reserved) {
    JNIEnv *env;
    if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) {
        (*env)->DeleteGlobalRef(env, bridge);
    }
}

static JNIEnv *begin_callback(int *attached) {
    JNIEnv *env = NULL;
    if (!vm) return NULL;
    jint status = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if ((*vm)->AttachCurrentThread(vm, (void *)&env, NULL) != JNI_OK) return NULL;
        *attached = 1;
    } else if (status != JNI_OK) {
        return NULL;
    }
    if ((*env)->PushLocalFrame(env, 4) < 0) {
        (*env)->ExceptionClear(env);
        if (*attached) (*vm)->DetachCurrentThread(vm);
        return NULL;
    }
    return env;
}

static int end_callback(JNIEnv *env, int attached) {
    int failed = (*env)->ExceptionCheck(env);
    if (failed) (*env)->ExceptionClear(env);
    (*env)->PopLocalFrame(env, NULL);
    if (attached) (*vm)->DetachCurrentThread(vm);
    return failed;
}

int xrayLookupUid(long long generation, int protocol, char *src, int src_port, char *dst, int dst_port) {
    int attached = 0;
    JNIEnv *env = begin_callback(&attached);
    if (!env) return -1;
    jstring source = (*env)->NewStringUTF(env, src);
    jstring destination = source ? (*env)->NewStringUTF(env, dst) : NULL;
    jint uid = destination ? (*env)->CallStaticIntMethod(env, bridge, lookup_uid, (jlong)generation,
                                                         protocol, source, src_port, destination, dst_port) : -1;
    return end_callback(env, attached) ? -1 : uid;
}

void xrayReportRoute(long long generation, int uid, char *rule, char *outbound, int domain) {
    int attached = 0;
    JNIEnv *env = begin_callback(&attached);
    if (!env) return;
    jstring name = (*env)->NewStringUTF(env, rule);
    jstring tag = name ? (*env)->NewStringUTF(env, outbound) : NULL;
    if (tag) (*env)->CallStaticVoidMethod(env, bridge, report_route, (jlong)generation, uid, name, tag, (jboolean)domain);
    end_callback(env, attached);
}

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
Java_com_yuybox_app_engine_xray_XrayNative_nativeStart(JNIEnv *env, jclass clazz,
                                                 jstring configJson, jint tunFd,
                                                 jstring homeDir, jlong generation) {
    char *config = NULL;
    char *home = NULL;
    char *error = NULL;

    (void)clazz;

    if (configJson == NULL) {
        return (*env)->NewStringUTF(env, "xray: configJson is null");
    }
    config = copy_jstring_utf(env, configJson);
    if (config == NULL) {
        return (*env)->ExceptionCheck(env) ? NULL : (*env)->NewStringUTF(env, "xray: config allocation failed");
    }
    if (homeDir != NULL) {
        home = copy_jstring_utf(env, homeDir);
        if (home == NULL) {
            free(config);
            return (*env)->ExceptionCheck(env) ? NULL : (*env)->NewStringUTF(env, "xray: home allocation failed");
        }
    }
    error = goXrayStart(config, (int)tunFd, home, generation);
    free(config);
    free(home);
    return take_jstring(env, error);
}

JNIEXPORT jstring JNICALL
Java_com_yuybox_app_engine_xray_XrayNative_nativeStop(JNIEnv *env, jclass clazz) {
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
