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

JNIEXPORT jint JNICALL Java_CustomSystemLoaderDefaultArchive_00024App_countDefinitions(
        JNIEnv* env, jclass klass, jstring name) {
    (void)klass;
    JavaVM* vm;
    jvmtiEnv* jvmti;
    if ((*env)->GetJavaVM(env, &vm) != JNI_OK ||
        (*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_9) != JNI_OK) return -1;
    const char* wanted = (*env)->GetStringUTFChars(env, name, NULL);
    if (wanted == NULL) return -2;
    jint count = 0;
    jclass* classes = NULL;
    if ((*jvmti)->GetLoadedClasses(jvmti, &count, &classes) != JVMTI_ERROR_NONE) {
        (*env)->ReleaseStringUTFChars(env, name, wanted);
        return -3;
    }
    jint found = 0;
    for (jint i = 0; i < count; i++) {
        char* signature = NULL;
        if ((*jvmti)->GetClassSignature(jvmti, classes[i], &signature, NULL) != JVMTI_ERROR_NONE) {
            found = -4;
        } else {
            if (found >= 0 && strcmp(signature, wanted) == 0) found++;
            (*jvmti)->Deallocate(jvmti, (unsigned char*)signature);
        }
        (*env)->DeleteLocalRef(env, classes[i]);
    }
    (*jvmti)->Deallocate(jvmti, (unsigned char*)classes);
    (*env)->ReleaseStringUTFChars(env, name, wanted);
    return found;
}
