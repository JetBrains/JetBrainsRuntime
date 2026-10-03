/*
 * Copyright (c) 2021, JetBrains s.r.o.. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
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
 */

#include <stdbool.h>

#include <wayland-client.h>
#include <wayland-cursor.h>

#include "xdg-shell.h"
#include "xdg-activation-v1.h"
#include "xdg-output-unstable-v1.h"
#include "primary-selection-unstable-v1.h"
#include "viewporter.h"
#include "fractional-scale-v1.h"
#include "relative-pointer-unstable-v1.h"
#include "pointer-gestures-unstable-v1.h"
#include "text-input-unstable-v3.h"
#include "xdg-decoration-unstable-v1.h"
#include "xdg-toplevel-icon-v1.h"
#include "cursor-shape-v1.h"
#include "ext-data-control-v1.h"

#include "jvm_md.h"
#include "jni_util.h"

#define CHECK_NULL_THROW_OOME_RETURN(env, x, msg, z)\
    do {                                        \
        if ((x) == NULL) {                      \
           JNU_ThrowOutOfMemoryError((env), (msg));\
           return (z);                          \
        }                                       \
    } while(0)                                  \

#define CHECK_NULL_THROW_IE(env, x, msg)        \
    do {                                        \
        if ((x) == NULL) {                      \
           JNU_ThrowInternalError((env), (msg));\
           return;                              \
        }                                       \
    } while(0)                                  \


extern struct wl_seat *wl_seat;
extern struct wl_display *wl_display;
extern struct wl_pointer *wl_pointer; // optional, check for NULL before use
extern struct wl_compositor *wl_compositor;
extern struct wl_subcompositor *wl_subcompositor;
extern struct xdg_wm_base *xdg_wm_base;
extern struct wp_viewporter *wp_viewporter;
extern struct wp_fractional_scale_manager_v1 *wp_fractional_scale_manager; // optional, check for NULL before use
extern struct xdg_activation_v1 *xdg_activation_v1; // optional, check for NULL before use
extern struct wl_cursor_theme *wl_cursor_theme;
extern struct wl_data_device_manager *wl_ddm;
extern struct zwp_primary_selection_device_manager_v1 *zwp_selection_dm; // optional, check for NULL before use
extern struct zxdg_output_manager_v1 *zxdg_output_manager_v1; // optional, check for NULL before use
extern struct zwp_relative_pointer_manager_v1* relative_pointer_manager;
extern struct zwp_text_input_manager_v3 *zwp_text_input_manager; // optional, check for NULL before use
extern struct zxdg_decoration_manager_v1* xdg_decoration_manager; // optional, check for NULL before use
extern struct xdg_toplevel_icon_manager_v1 *xdg_toplevel_icon_manager; // optional, check for NULL before use
extern struct wp_cursor_shape_manager_v1 *wp_cursor_shape_manager; // optional, check for NULL before use
extern struct wp_cursor_shape_device_v1 *cursor_shape_device; // optional, check for NULL before use; always NULL when wl_pointer is NULL
extern struct ext_data_control_manager_v1 *ext_data_control_manager; // optional, check for NULL before use

extern int num_of_outstanding_sync;

JNIEnv *getEnv();

// Utilities for managing exceptions in Wayland callbacks, where we can't throw directly.
// Instead, we save the exception being thrown, and rethrow it when we return from libwayland code.
bool wlListenerCheckException(JNIEnv *env);
void wlListenerThrowInternalError(JNIEnv *env, const char *message);
bool wlRethrowPendingListenerException(JNIEnv *env);

// Convert UTF-8 null-terminated string into java.lang.String.
// For invalid UTF-8, replaces invalid byte sequences with replacement characters.
// Returns a local ref.
// Returns NULL and throws an exception on error (most likely OOM).
// Also returns NULL when passed NULL.
// Must only be called after WLToolkit.initIDs()
// Must not be called with exception pending.
jstring wlUtf8ToJavaString(JNIEnv *env, const char *cstring);

// Convert java.lang.String into a UTF-8 null-terminated string.
// The caller must free() the returned string.
// NOTE: If Java string contains embedded null bytes, the resulting string will be silently truncated.
// Returns NULL and throws an exception on error (most likely OOM).
// Also returns NULL when passed NULL.
// Must only be called after WLToolkit.initIDs()
// Must not be called with exception pending.
char *wlJavaStringToUtf8(JNIEnv *env, jstring string);

int wlFlushToServer(JNIEnv* env);
struct wl_cursor_theme *getCursorTheme(int scale);

struct wl_shm_pool *CreateShmPool(size_t size, const char *name, void **data, int* poolFDPtr);
