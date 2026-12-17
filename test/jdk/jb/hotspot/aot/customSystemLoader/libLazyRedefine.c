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
#include <string.h>

// Loaded by poc.lazy.LazyApp (System.load) after the start, or as a startup agent (-agentpath): a JVMTI environment
// with the redefine and retransform capabilities, used from Java through two native methods.
static jvmtiEnv* jvmti;

static jint init_env(JavaVM* vm) {
  if (jvmti != NULL) return JNI_OK;
  if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK) return JNI_ERR;
  jvmtiCapabilities caps;
  memset(&caps, 0, sizeof(caps));
  caps.can_redefine_classes = 1;
  caps.can_retransform_classes = 1;
  if ((*jvmti)->AddCapabilities(jvmti, &caps) != JVMTI_ERROR_NONE) return JNI_ERR;
  return JNI_OK;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
  return init_env(vm) == JNI_OK ? JNI_VERSION_1_8 : JNI_ERR;
}

// Also usable as a startup agent (-agentpath): the environment exists before the binding.
JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void* reserved) {
  return init_env(vm);
}

JNIEXPORT jint JNICALL Java_poc_lazy_LazyApp_redefine(JNIEnv* jni, jclass cls, jclass target, jbyteArray bytes) {
  jvmtiClassDefinition def;
  def.klass = target;
  def.class_byte_count = (*jni)->GetArrayLength(jni, bytes);
  def.class_bytes = (const unsigned char*)(*jni)->GetByteArrayElements(jni, bytes, NULL);
  jvmtiError err = (*jvmti)->RedefineClasses(jvmti, 1, &def);
  (*jni)->ReleaseByteArrayElements(jni, bytes, (jbyte*)def.class_bytes, JNI_ABORT);
  return (jint)err;
}

JNIEXPORT jint JNICALL Java_poc_lazy_LazyApp_retransform(JNIEnv* jni, jclass cls, jclass target) {
  return (jint)(*jvmti)->RetransformClasses(jvmti, 1, &target);
}
