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
#include <stdlib.h>
#include <string.h>

// poc.lazy.LazyApp.jniDefine(name, loader, bytes): JNI DefineClass, no class-loading lock taken.
JNIEXPORT jclass JNICALL Java_poc_lazy_LazyApp_jniDefine(JNIEnv* jni, jclass cls, jstring name, jobject loader,
                                                        jbyteArray bytes) {
  const char* utf = (*jni)->GetStringUTFChars(jni, name, NULL);
  char* internal = strdup(utf);
  (*jni)->ReleaseStringUTFChars(jni, name, utf);
  for (char* c = internal; *c != '\0'; c++) {
    if (*c == '.') *c = '/';
  }
  jsize len = (*jni)->GetArrayLength(jni, bytes);
  jbyte* data = (*jni)->GetByteArrayElements(jni, bytes, NULL);
  jclass result = (*jni)->DefineClass(jni, internal, loader, data, len);
  (*jni)->ReleaseByteArrayElements(jni, bytes, data, JNI_ABORT);
  free(internal);
  return result;
}
