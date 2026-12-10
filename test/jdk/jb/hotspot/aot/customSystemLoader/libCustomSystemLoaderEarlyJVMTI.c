/*
 * Copyright (c) 2026, JetBrains s.r.o. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 *
 */

#include <jni.h>
#include <jvmti.h>
#include <stdio.h>
#include <string.h>

static const char* mode_name;
static jobject public_system_loader;
static int hooks_enabled;
static int early_hooks;
static int early_vmstart;
static int primordial_hook_seen;
static int vmstart_seen;
static int target_hook_seen;
static int target_loader_matches;
static int agent_error;

static void error(const char* operation, int code) {
    agent_error = 1;
    printf("AGENT_ERROR: %s (%d)\n", operation, code);
    fflush(stdout);
}

static int jni_failed(JNIEnv* env, const char* operation) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        error(operation, -1);
        return 1;
    }
    return 0;
}

static void set_property(JNIEnv* env, const char* name, int value) {
    jclass system = (*env)->FindClass(env, "java/lang/System");
    if (jni_failed(env, "FindClass System") || system == NULL) return;
    jmethodID method = (*env)->GetStaticMethodID(env, system, "setProperty",
        "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    if (jni_failed(env, "System.setProperty method") || method == NULL) return;
    jstring key = (*env)->NewStringUTF(env, name);
    if (jni_failed(env, "property key") || key == NULL) return;
    jstring val = (*env)->NewStringUTF(env, value ? "true" : "false");
    if (jni_failed(env, "property value") || val == NULL) return;
    (*env)->CallStaticObjectMethod(env, system, method, key, val);
    jni_failed(env, "System.setProperty");
}

static void JNICALL class_hook(jvmtiEnv* jvmti, JNIEnv* env, jclass redefining,
        jobject loader, const char* name, jobject domain, jint length,
        const unsigned char* bytes, jint* new_length, unsigned char** new_bytes) {
    (void)redefining; (void)domain; (void)length; (void)bytes;
    (void)new_length; (void)new_bytes;
    jvmtiPhase phase;
    jvmtiError err = (*jvmti)->GetPhase(jvmti, &phase);
    if (err != JVMTI_ERROR_NONE) { error("GetPhase in class hook", err); return; }
    if (phase == JVMTI_PHASE_PRIMORDIAL) primordial_hook_seen = 1;
    if (name != NULL && strcmp(name, "CustomSystemLoaderEarlyJVMTI$App") == 0) {
        target_hook_seen++;
        if (phase != JVMTI_PHASE_LIVE) error("application hook not in live phase", phase);
        target_loader_matches = public_system_loader != NULL &&
            (*env)->IsSameObject(env, loader, public_system_loader);
        if (!target_loader_matches) {
            error("application hook used a wrong system loader", 0);
        } else {
            printf("APPLICATION_CLASS_HOOK_PUBLIC_LOADER_OK\n");
            fflush(stdout);
        }
    }
}

static void JNICALL vm_start(jvmtiEnv* jvmti, JNIEnv* env) {
    jvmtiPhase phase;
    jvmtiError err = (*jvmti)->GetPhase(jvmti, &phase);
    if (err != JVMTI_ERROR_NONE) { error("GetPhase in VMStart", err); return; }
    if (phase != JVMTI_PHASE_START) error("VMStart phase", phase);
    vmstart_seen++;
    if (strcmp(mode_name, "vmstart_find") == 0) {
        jclass target = (*env)->FindClass(env, "CustomSystemLoaderEarlyJVMTI$App");
        jthrowable exception = (*env)->ExceptionOccurred(env);
        if (exception != NULL) {
            (*env)->ExceptionClear(env);
            jclass expected = (*env)->FindClass(env, "java/lang/NoClassDefFoundError");
            if (jni_failed(env, "FindClass NoClassDefFoundError") || expected == NULL) return;
            if (target != NULL || !(*env)->IsInstanceOf(env, exception, expected)) {
                error("unexpected VMStart FindClass exception", 0);
            } else {
                printf("VMSTART_APPLICATION_ABSENT\n");
            }
            (*env)->DeleteLocalRef(env, expected);
            (*env)->DeleteLocalRef(env, exception);
        } else if (target != NULL) {
            printf("VMSTART_APPLICATION_FOUND\n");
            (*env)->DeleteLocalRef(env, target);
        } else {
            error("VMStart FindClass returned null without exception", 0);
        }
    }
    printf("VMSTART_CALLBACK=%s\n", mode_name);
    fflush(stdout);
}

static void JNICALL vm_init(jvmtiEnv* jvmti, JNIEnv* env, jthread thread) {
    (void)thread;
    jvmtiPhase phase;
    jvmtiError err = (*jvmti)->GetPhase(jvmti, &phase);
    if (err != JVMTI_ERROR_NONE || phase != JVMTI_PHASE_LIVE) {
        error("VMInit phase", err); return;
    }
    if ((*env)->PushLocalFrame(env, 64) != JNI_OK) { error("PushLocalFrame", 0); return; }
    jclass loader_class = (*env)->FindClass(env, "java/lang/ClassLoader");
    if (jni_failed(env, "FindClass ClassLoader") || loader_class == NULL) goto done;
    jmethodID get_system = (*env)->GetStaticMethodID(env, loader_class, "getSystemClassLoader",
                                                   "()Ljava/lang/ClassLoader;");
    if (jni_failed(env, "getSystemClassLoader method") || get_system == NULL) goto done;
    jobject system = (*env)->CallStaticObjectMethod(env, loader_class, get_system);
    if (jni_failed(env, "getSystemClassLoader") || system == NULL) goto done;
    public_system_loader = (*env)->NewGlobalRef(env, system);
    if (jni_failed(env, "NewGlobalRef") || public_system_loader == NULL) goto done;

    jclass target = (*env)->FindClass(env, "CustomSystemLoaderEarlyJVMTI$App");
    if (jni_failed(env, "FindClass application from VMInit") || target == NULL) goto done;
    jobject defining_loader = NULL;
    err = (*jvmti)->GetClassLoader(jvmti, target, &defining_loader);
    if (err != JVMTI_ERROR_NONE) { error("GetClassLoader", err); goto done; }
    if (!(*env)->IsSameObject(env, system, defining_loader)) {
        error("VMInit FindClass used builtin instead of public system loader", 0); goto done;
    }
    if (vmstart_seen != 1) error("VMStart callback count", vmstart_seen);
    if (hooks_enabled && (target_hook_seen != 1 || !target_loader_matches)) {
        error("application class hook not observed", target_hook_seen);
    }
    if (early_hooks && !primordial_hook_seen) error("primordial class hook not observed", 0);
    set_property(env, "test.native.agent.vminit", !agent_error);
    set_property(env, "test.native.agent.vmstart", vmstart_seen == 1);
    set_property(env, "test.native.agent.hook", target_hook_seen == 1 && target_loader_matches);
    set_property(env, "test.native.agent.primordial", primordial_hook_seen);
    printf("VMINIT_FIND_CLASS_PUBLIC_LOADER_OK\n");
    fflush(stdout);
 done:
    (*env)->PopLocalFrame(env, NULL);
}

static void JNICALL vm_death(jvmtiEnv* jvmti, JNIEnv* env) {
    (void)jvmti;
    if (public_system_loader != NULL) {
        (*env)->DeleteGlobalRef(env, public_system_loader);
        public_system_loader = NULL;
    }
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void* reserved) {
    (void)reserved;
    jvmtiEnv* jvmti = NULL;
    if (options == NULL) return JNI_ERR;
    if (strcmp(options, "passive") == 0) mode_name = "passive";
    else if (strcmp(options, "vmstart_find") == 0) mode_name = "vmstart_find";
    else if (strcmp(options, "hook") == 0) { mode_name = "hook"; hooks_enabled = 1; }
    else if (strcmp(options, "early_hook") == 0) {
        mode_name = "early_hook"; hooks_enabled = 1; early_hooks = 1;
    } else if (strcmp(options, "early_start") == 0) {
        mode_name = "early_start"; early_vmstart = 1;
    } else return JNI_ERR;
    if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_9) != JNI_OK) return JNI_ERR;
    jvmtiCapabilities caps;
    memset(&caps, 0, sizeof(caps));
    caps.can_generate_all_class_hook_events = hooks_enabled;
    caps.can_generate_early_class_hook_events = early_hooks;
    caps.can_generate_early_vmstart = early_vmstart;
    jvmtiError err = (*jvmti)->AddCapabilities(jvmti, &caps);
    if (err != JVMTI_ERROR_NONE) { error("AddCapabilities", err); return JNI_ERR; }
    memset(&caps, 0, sizeof(caps));
    err = (*jvmti)->GetCapabilities(jvmti, &caps);
    if (err != JVMTI_ERROR_NONE ||
        caps.can_generate_early_class_hook_events != (unsigned int)early_hooks ||
        caps.can_generate_early_vmstart != (unsigned int)early_vmstart) {
        error("GetCapabilities", err); return JNI_ERR;
    }
    jvmtiEventCallbacks callbacks;
    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.ClassFileLoadHook = class_hook;
    callbacks.VMStart = vm_start;
    callbacks.VMInit = vm_init;
    callbacks.VMDeath = vm_death;
    err = (*jvmti)->SetEventCallbacks(jvmti, &callbacks, sizeof(callbacks));
    if (err != JVMTI_ERROR_NONE) { error("SetEventCallbacks", err); return JNI_ERR; }
    jvmtiEvent events[] = {JVMTI_EVENT_VM_START, JVMTI_EVENT_VM_INIT, JVMTI_EVENT_VM_DEATH};
    for (unsigned int i = 0; i < sizeof(events) / sizeof(events[0]); i++) {
        err = (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, events[i], NULL);
        if (err != JVMTI_ERROR_NONE) { error("enable lifecycle event", err); return JNI_ERR; }
    }
    if (hooks_enabled) {
        err = (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL);
        if (err != JVMTI_ERROR_NONE) { error("enable class hook", err); return JNI_ERR; }
    }
    printf("AGENT_READY=%s\n", mode_name);
    fflush(stdout);
    return JNI_OK;
}
