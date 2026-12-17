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
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

// Loaded in the live phase (jcmd JVMTI.agent_load <lib> observe|modify|reenter|slow|replace:<name>:<file>|throw:<name>|
// reenterthrow:<name>|reentername:<name>): enables ClassFileLoadHook and reports
// the hook for classes of poc.lazy; "modify" returns the same bytes in a new buffer, which the VM treats as a
// transformed class file.
static jvmtiEnv* jvmti;
static int modify;
static int reenter;
static int reentered;
static int slow;  // "slow": the hook of poc/lazy/Leaf takes 2 s (a concurrent request must wait for it)
// "replace:<internal class name>:<class file>": the hook of that class returns the bytes of the file
static char replace_name[256];
static unsigned char* replace_bytes;
static jint replace_len;

static int read_replacement(const char* spec) {
  const char* colon = strchr(spec, ':');
  if (colon == NULL || (size_t)(colon - spec) >= sizeof(replace_name)) return 0;
  memcpy(replace_name, spec, colon - spec);
  replace_name[colon - spec] = '\0';
  FILE* f = fopen(colon + 1, "rb");
  if (f == NULL) return 0;
  fseek(f, 0, SEEK_END);
  long len = ftell(f);
  fseek(f, 0, SEEK_SET);
  replace_bytes = (unsigned char*)malloc(len);
  replace_len = (jint)fread(replace_bytes, 1, len, f);
  fclose(f);
  return replace_len == len;
}

// "reenter": in the hook for reenter_name (default poc/lazy/Leaf), the same thread requests that class from the same
// loader (Class.forName(name, false, loader)) and reports the outcome.
// "gatefirst:<internal name>": the hook waits until poc.lazy.LazyApp.hookGate is set, then requests the class.
static char reenter_name[256] = "poc/lazy/Leaf";
static int gate_first;    // "gatefirst:"
// "throw:<internal name>": the first hook of that class leaves a pending IllegalStateException (JNI ThrowNew).
// "reenterthrow:<internal name>": as "reenter", then the outer hook leaves the exception pending.
static char throw_name[256];
static int throw_after_reenter;
static int thrown;

static void throw_from_hook(JNIEnv* jni, const char* name) {
  thrown = 1;
  char message[300];
  snprintf(message, sizeof(message), "thrown by the hook of %s", name);
  (*jni)->ThrowNew(jni, (*jni)->FindClass(jni, "java/lang/IllegalStateException"), message);
  printf("CFLH threw for %s\n", name); fflush(stdout);
}

static jclass class_class(JNIEnv* jni, jmethodID* for_name) {
  jclass cls = (*jni)->FindClass(jni, "java/lang/Class");
  *for_name = (*jni)->GetStaticMethodID(jni, cls, "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
  return cls;
}

// Waits (up to 60 s) for poc.lazy.LazyApp.hookGate of the loader that defines the hooked class.
static void wait_for_gate(JNIEnv* jni, jobject loader) {
  jmethodID for_name;
  jclass cls = class_class(jni, &for_name);
  jclass app = (jclass)(*jni)->CallStaticObjectMethod(jni, cls, for_name, (*jni)->NewStringUTF(jni, "poc.lazy.LazyApp"),
                                                      JNI_FALSE, loader);
  jfieldID gate = (*jni)->GetStaticFieldID(jni, app, "hookGate", "Z");
  (*jni)->SetStaticBooleanField(jni, app, (*jni)->GetStaticFieldID(jni, app, "hookWaiting", "Z"), JNI_TRUE);
  int i = 0;
  for (; i < 6000 && !(*jni)->GetStaticBooleanField(jni, app, gate); i++) {
    usleep(10000);
  }
  printf("HOOK_GATE %s\n", i < 6000 ? "opened" : "timeout"); fflush(stdout);
}

static void request_class(JNIEnv* jni, jobject loader, const char* tag) {
  jmethodID for_name;
  jclass cls = class_class(jni, &for_name);
  char binary[256];
  snprintf(binary, sizeof(binary), "%s", reenter_name);
  for (char* c = binary; *c != '\0'; c++) {
    if (*c == '/') *c = '.';
  }
  jstring name = (*jni)->NewStringUTF(jni, binary);
  jobject result = (*jni)->CallStaticObjectMethod(jni, cls, for_name, name, JNI_FALSE, loader);
  jthrowable error = (*jni)->ExceptionOccurred(jni);
  if (error != NULL) {
    (*jni)->ExceptionClear(jni);
    jclass object = (*jni)->FindClass(jni, "java/lang/Object");
    jmethodID to_string = (*jni)->GetMethodID(jni, object, "toString", "()Ljava/lang/String;");
    jstring text = (jstring)(*jni)->CallObjectMethod(jni, error, to_string);
    const char* chars = (*jni)->GetStringUTFChars(jni, text, NULL);
    printf("%s exception %s\n", tag, chars);
    (*jni)->ReleaseStringUTFChars(jni, text, chars);
  } else {
    printf("%s %s\n", tag, result != NULL ? "class" : "null");
  }
  fflush(stdout);
}

static void JNICALL hook(jvmtiEnv* env, JNIEnv* jni, jclass redefined, jobject loader, const char* name, jobject pd,
                         jint len, const unsigned char* data, jint* new_len, unsigned char** new_data) {
  if (name == NULL || strncmp(name, "poc/lazy/", 9) != 0) return;
  printf("CFLH %s %d bytes\n", name, (int)len); fflush(stdout);
  if (slow && strcmp(name, "poc/lazy/Leaf") == 0) {
    sleep(2);
  }
  if (reenter && !reentered && strcmp(name, reenter_name) == 0) {
    reentered = 1;
    if (gate_first) {
      wait_for_gate(jni, loader);
    }
    request_class(jni, loader, "REENTER");
    printf("REENTER returned to the outer hook\n"); fflush(stdout);
    if (throw_after_reenter) {
      throw_from_hook(jni, name);
      return;
    }
  }
  if (!thrown && !throw_after_reenter && throw_name[0] != '\0' && strcmp(name, throw_name) == 0) {
    throw_from_hook(jni, name);
    return;
  }
  if (replace_bytes != NULL && strcmp(name, replace_name) == 0) {
    unsigned char* copy;
    if ((*env)->Allocate(env, replace_len, &copy) == JVMTI_ERROR_NONE) {
      memcpy(copy, replace_bytes, replace_len);
      *new_len = replace_len;
      *new_data = copy;
      printf("CFLH replaced %s (%d bytes)\n", name, (int)replace_len); fflush(stdout);
    }
  } else if (modify) {  // the same bytes in a new buffer: the VM treats the class file as changed
    unsigned char* copy;
    if ((*env)->Allocate(env, len, &copy) == JVMTI_ERROR_NONE) {
      memcpy(copy, data, len);
      *new_len = len;
      *new_data = copy;
    }
  }
}

JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM* vm, char* options, void* reserved) {
  modify = options != NULL && strcmp(options, "modify") == 0;
  reenter = options != NULL && strcmp(options, "reenter") == 0;
  if (options != NULL && strncmp(options, "gatefirst:", 10) == 0) {
    gate_first = 1;
    reenter = 1;
    snprintf(reenter_name, sizeof(reenter_name), "%s", options + 10);
  }
  slow = options != NULL && strcmp(options, "slow") == 0;
  if (options != NULL && strncmp(options, "replace:", 8) == 0 && !read_replacement(options + 8)) return JNI_ERR;
  if (options != NULL && strncmp(options, "throw:", 6) == 0) {
    snprintf(throw_name, sizeof(throw_name), "%s", options + 6);
  }
  if (options != NULL && strncmp(options, "reentername:", 12) == 0) {  // "reenter" for the given class
    reenter = 1;
    snprintf(reenter_name, sizeof(reenter_name), "%s", options + 12);
  }
  if (options != NULL && strncmp(options, "reenterthrow:", 13) == 0) {
    reenter = 1;
    throw_after_reenter = 1;
    snprintf(reenter_name, sizeof(reenter_name), "%s", options + 13);
  }
  if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK) return JNI_ERR;
  jvmtiCapabilities caps; memset(&caps, 0, sizeof(caps));
  caps.can_generate_all_class_hook_events = 1;
  if ((*jvmti)->AddCapabilities(jvmti, &caps) != JVMTI_ERROR_NONE) return JNI_ERR;
  jvmtiEventCallbacks cb; memset(&cb, 0, sizeof(cb));
  cb.ClassFileLoadHook = hook;
  (*jvmti)->SetEventCallbacks(jvmti, &cb, sizeof(cb));
  (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL);
  printf("AGENT_ATTACHED %s\n", throw_after_reenter ? "reenterthrow" : throw_name[0] != '\0' ? "throw" : modify ? "modify"
         : reenter ? "reenter" : slow ? "slow" : replace_bytes != NULL ? "replace" : "observe");
  fflush(stdout);
  return JNI_OK;
}

// At startup (-agentpath:<lib>=<when>-observe|<when>-modify): the class hook capability at OnLoad; the hook enabled
// at once (onload-*: the hook is in use when the AOT cache is mapped), in the VMStart callback (vmstart-*: before the
// binding of the custom system loader in initPhase3; the start phase cannot enable events, the error is reported) or
// in the VMInit callback (vminit-*: after the binding).
static void JNICALL vm_init(jvmtiEnv* env, JNIEnv* jni, jthread thread) {
  jvmtiError err = (*env)->SetEventNotificationMode(env, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL);
  printf("AGENT_HOOK_ENABLED vminit %d\n", (int)err); fflush(stdout);
}

static void JNICALL vm_start(jvmtiEnv* env, JNIEnv* jni) {
  jvmtiError err = (*env)->SetEventNotificationMode(env, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL);
  printf("AGENT_HOOK_ENABLED vmstart %d\n", (int)err); fflush(stdout);
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void* reserved) {
  int at_vminit = options != NULL && strncmp(options, "vminit-", 7) == 0;
  int at_vmstart = options != NULL && strncmp(options, "vmstart-", 8) == 0;
  modify = options != NULL && strstr(options, "-modify") != NULL;
  if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK) return JNI_ERR;
  jvmtiCapabilities caps; memset(&caps, 0, sizeof(caps));
  caps.can_generate_all_class_hook_events = 1;
  if ((*jvmti)->AddCapabilities(jvmti, &caps) != JVMTI_ERROR_NONE) return JNI_ERR;
  jvmtiEventCallbacks cb; memset(&cb, 0, sizeof(cb));
  cb.ClassFileLoadHook = hook;
  cb.VMInit = vm_init;
  cb.VMStart = vm_start;
  (*jvmti)->SetEventCallbacks(jvmti, &cb, sizeof(cb));
  if (at_vminit) {
    (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, NULL);
  } else if (at_vmstart) {
    (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_START, NULL);
  } else {
    (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL);
  }
  printf("AGENT_ONLOAD %s\n", options); fflush(stdout);
  return JNI_OK;
}
