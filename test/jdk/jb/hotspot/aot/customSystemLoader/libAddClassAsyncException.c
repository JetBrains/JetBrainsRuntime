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

// -agentpath:<lib>=<class signature, e.g. Lpoc/lazy/Leaf;>: a breakpoint in ClassLoader.addClass right after the
// classes.add(c) call returned (still inside the synchronized block); when the thread "async-target" reaches it for
// that class, the agent stops the thread with an InternalError (JVMTI StopThread: an asynchronous exception, as a
// debugger's ThreadReference.stop). Once.

static jvmtiEnv* jvmti;
static char target[256];
static jmethodID add_class;
static jlocation after_add = -1;
static int fired;

static void JNICALL breakpoint(jvmtiEnv* env, JNIEnv* jni, jthread thread, jmethodID method, jlocation location) {
  if (fired || method != add_class || location != after_add) return;
  jvmtiThreadInfo info;
  if ((*env)->GetThreadInfo(env, thread, &info) != JVMTI_ERROR_NONE || info.name == NULL ||
      strcmp(info.name, "async-target") != 0) return;
  jobject cls;
  if ((*env)->GetLocalObject(env, thread, 0, 1, &cls) != JVMTI_ERROR_NONE || cls == NULL) return;
  char* sig;
  if ((*env)->GetClassSignature(env, (jclass)cls, &sig, NULL) != JVMTI_ERROR_NONE) return;
  int match = strcmp(sig, target) == 0;
  (*env)->Deallocate(env, (unsigned char*)sig);
  if (!match) return;
  fired = 1;
  jclass error_class = (*jni)->FindClass(jni, "java/lang/InternalError");
  jmethodID init = (*jni)->GetMethodID(jni, error_class, "<init>", "(Ljava/lang/String;)V");
  jobject error = (*jni)->NewObject(jni, error_class, init, (*jni)->NewStringUTF(jni, "asynchronous (JVMTI StopThread)"));
  jvmtiError err = (*env)->StopThread(env, thread, error);
  printf("ASYNC_STOP_THREAD %s err=%d\n", target, (int)err);
  fflush(stdout);
}

static void JNICALL vm_init(jvmtiEnv* env, JNIEnv* jni, jthread thread) {
  jclass loader = (*jni)->FindClass(jni, "java/lang/ClassLoader");
  add_class = (*jni)->GetMethodID(jni, loader, "addClass", "(Ljava/lang/Class;)V");
  jint count;
  unsigned char* code;
  if (add_class == NULL || (*env)->GetBytecodes(env, add_class, &count, &code) != JVMTI_ERROR_NONE) {
    printf("ASYNC_AGENT no ClassLoader.addClass bytecodes\n");
    return;
  }
  // invokevirtual (0xb6, 3 bytes) followed by pop (0x57): the location after the pop
  for (jint i = 0; i + 3 < count; i++) {
    if (code[i] == 0xb6 && code[i + 3] == 0x57) {
      after_add = i + 4;
      break;
    }
  }
  (*env)->Deallocate(env, code);
  jvmtiError err = (*env)->SetBreakpoint(env, add_class, after_add);
  printf("ASYNC_AGENT breakpoint ClassLoader.addClass@%d err=%d\n", (int)after_add, (int)err);
  fflush(stdout);
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void* reserved) {
  if (options == NULL || strlen(options) >= sizeof(target)) return JNI_ERR;
  strcpy(target, options);
  if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK) return JNI_ERR;
  jvmtiCapabilities caps;
  memset(&caps, 0, sizeof(caps));
  caps.can_generate_breakpoint_events = 1;
  caps.can_signal_thread = 1;
  caps.can_get_bytecodes = 1;
  caps.can_access_local_variables = 1;
  if ((*jvmti)->AddCapabilities(jvmti, &caps) != JVMTI_ERROR_NONE) return JNI_ERR;
  jvmtiEventCallbacks cb;
  memset(&cb, 0, sizeof(cb));
  cb.Breakpoint = breakpoint;
  cb.VMInit = vm_init;
  (*jvmti)->SetEventCallbacks(jvmti, &cb, sizeof(cb));
  (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, NULL);
  (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_BREAKPOINT, NULL);
  return JNI_OK;
}
