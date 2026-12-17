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

#include <stdio.h>
#include <string.h>
#include "jvmti.h"

// Startup agent (-agentpath:<lib>=<internal name of the trigger>:<binary name of the request>): in the ClassLoad
// callback of the trigger class, requests the other class from the trigger's loader on the same thread
// (Class.forName(name, false, loader)) and reports the outcome. The special request "throw" leaves a JNI
// exception pending instead. ClassLoad is posted after the dictionary update.
static jvmtiEnv* jvmti;
static char trigger[256];  // class signature, "L<internal name>;"
static char request[256];
static int requested;

static void JNICALL class_load(jvmtiEnv* env, JNIEnv* jni, jthread thread, jclass klass) {
  char* sig = NULL;
  if (requested || (*env)->GetClassSignature(env, klass, &sig, NULL) != JVMTI_ERROR_NONE) return;
  int match = strcmp(sig, trigger) == 0;
  (*env)->Deallocate(env, (unsigned char*)sig);
  if (!match) return;
  requested = 1;
  if (strcmp(request, "throw") == 0) {
    jclass exception = (*jni)->FindClass(jni, "java/lang/IllegalStateException");
    if (exception != NULL) {
      (*jni)->ThrowNew(jni, exception, "ClassLoad callback failed");
    }
    return;
  }
  jobject loader = NULL;
  (*env)->GetClassLoader(env, klass, &loader);
  jclass cls = (*jni)->FindClass(jni, "java/lang/Class");
  jmethodID for_name = (*jni)->GetStaticMethodID(jni, cls, "forName",
                                                 "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
  jstring name = (*jni)->NewStringUTF(jni, request);
  jobject result = (*jni)->CallStaticObjectMethod(jni, cls, for_name, name, JNI_FALSE, loader);
  jthrowable error = (*jni)->ExceptionOccurred(jni);
  if (error != NULL) {
    (*jni)->ExceptionClear(jni);
    jclass object = (*jni)->FindClass(jni, "java/lang/Object");
    jmethodID to_string = (*jni)->GetMethodID(jni, object, "toString", "()Ljava/lang/String;");
    jstring text = (jstring)(*jni)->CallObjectMethod(jni, error, to_string);
    const char* chars = (*jni)->GetStringUTFChars(jni, text, NULL);
    printf("CLASSLOAD_REQUEST %s exception %s\n", request, chars);
    (*jni)->ReleaseStringUTFChars(jni, text, chars);
  } else {
    printf("CLASSLOAD_REQUEST %s %s\n", request, result != NULL ? "class" : "null");
  }
  fflush(stdout);
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void* reserved) {
  const char* colon = options != NULL ? strchr(options, ':') : NULL;
  if (colon == NULL || (size_t)(colon - options) + 3 > sizeof(trigger) || strlen(colon + 1) >= sizeof(request)) {
    return JNI_ERR;
  }
  snprintf(trigger, sizeof(trigger), "L%.*s;", (int)(colon - options), options);
  snprintf(request, sizeof(request), "%s", colon + 1);
  if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK) return JNI_ERR;
  jvmtiEventCallbacks cb;
  memset(&cb, 0, sizeof(cb));
  cb.ClassLoad = class_load;
  (*jvmti)->SetEventCallbacks(jvmti, &cb, sizeof(cb));
  (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_LOAD, NULL);
  printf("CLASSLOAD_AGENT %s -> %s\n", trigger, request);
  fflush(stdout);
  return JNI_OK;
}
