/*
 * Copyright (c) 2022-2024, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2022-2025, JetBrains s.r.o.. All rights reserved.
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

#include "relative-pointer-unstable-v1.h"
#include "xdg-decoration-unstable-v1.h"
#ifdef HEADLESS
    #error This file should not be included in headless library
#endif

#include <WLToolkit.h>
#include <WLKeyboard.h>

#include <stdbool.h>
#include <stdlib.h>
#include <dlfcn.h>
#include <string.h>
#include <poll.h>
#include <errno.h>
#include <Trace.h>
#include <assert.h>
#include <sys/mman.h>
#include <unistd.h>
#include <time.h>
#include <dlfcn.h>

#include "jvm_md.h"
#include "JNIUtilities.h"
#include "awt.h"
#include "sun_awt_wl_WLToolkit.h"
#include "sun_awt_wl_WLDisplay.h"
#include "memory_utils.h"
#include "java_awt_event_KeyEvent.h"

#define CHECK_WL_INTERFACE(var, name) if (!(var)) { JNU_ThrowByName(env, "java/awt/AWTError", "Can't bind to the " name " interface"); }

extern JavaVM *jvm;

struct wl_display *wl_display = NULL;
struct wl_shm *wl_shm = NULL;
struct wl_compositor *wl_compositor = NULL;
struct wl_subcompositor *wl_subcompositor = NULL;
struct xdg_wm_base *xdg_wm_base = NULL;
struct wp_viewporter *wp_viewporter = NULL;
struct wp_fractional_scale_manager_v1 *wp_fractional_scale_manager = NULL; // optional, check for NULL before use
struct xdg_activation_v1 *xdg_activation_v1 = NULL; // optional, check for NULL before use
struct wl_seat     *wl_seat = NULL;
struct wl_keyboard *wl_keyboard; // optional, check for NULL before use
struct wl_pointer  *wl_pointer; // optional, check for NULL before use
struct zwp_relative_pointer_manager_v1* relative_pointer_manager; // optional, check for NULL before use
static struct zwp_relative_pointer_v1 *relative_pointer; // optional, check for NULL before use; always NULL when wl_pointer is NULL
static struct zwp_pointer_gestures_v1 *pointer_gestures; // optional, check for NULL before use
static struct zwp_pointer_gesture_pinch_v1 *pointer_gesture_pinch; // optional, check for NULL before use; always NULL when wl_pointer is NULL
#ifdef ZWP_POINTER_GESTURES_V1_GET_HOLD_GESTURE_SINCE_VERSION
static struct zwp_pointer_gesture_hold_v1 *pointer_gesture_hold; // optional, check for NULL before use; always NULL when wl_pointer is NULL
#endif
struct zxdg_decoration_manager_v1* xdg_decoration_manager; // optional, check for NULL before use

#define MAX_CURSOR_SCALE 100
struct wl_cursor_theme *cursor_themes[MAX_CURSOR_SCALE] = {NULL};

struct wl_data_device_manager *wl_ddm = NULL;
struct zwp_primary_selection_device_manager_v1 *zwp_selection_dm = NULL; // optional, check for NULL before use
struct zxdg_output_manager_v1 *zxdg_output_manager_v1 = NULL; // optional, check for NULL before use

struct zwp_text_input_manager_v3 *zwp_text_input_manager = NULL; // optional, check for NULL before use
struct xdg_toplevel_icon_manager_v1 *xdg_toplevel_icon_manager; // optional, check for NULL before use
struct ext_data_control_manager_v1 *ext_data_control_manager = NULL; // optional, check for NULL before use

struct wp_cursor_shape_manager_v1 *wp_cursor_shape_manager; // optional, check for NULL before use
struct wp_cursor_shape_device_v1 *cursor_shape_device; // optional, check for NULL before use; always NULL when wl_pointer is NULL

int num_of_outstanding_sync = 0;
static bool waiting_for_xdg_toplevel_icon_manager_done = false;

static _Thread_local jthrowable pendingListenerException = NULL; // global ref
static _Thread_local int pendingListenerExceptionCount = 0;
#define MAX_PENDING_LISTENER_EXCEPTIONS 10

// This group of definitions corresponds to declarations from awt.h
jclass    tkClass = NULL;
jmethodID awtLockMID = NULL;
jmethodID awtUnlockMID = NULL;
jmethodID awtWaitMID = NULL;
jmethodID awtNotifyMID = NULL;
jmethodID awtNotifyAllMID = NULL;
jboolean  awtLockInited = JNI_FALSE;

static jmethodID dispatchPointerEventMID;
static jclass pointerEventClass;
static jmethodID pointerEventFactoryMID;
static jfieldID hasEnterEventFID;
static jfieldID hasLeaveEventFID;
static jfieldID hasMotionEventFID;
static jfieldID hasButtonEventFID;
static jfieldID hasAxisSourceEventFID;
static jfieldID serialFID;
static jfieldID surfaceFID;
static jfieldID latestTimestampFID;
static jfieldID surfaceXFID;
static jfieldID surfaceYFID;
static jfieldID motionTimestampFID;
static jfieldID buttonTimestampFID;
static jfieldID buttonCodeFID;
static jfieldID isButtonPressedFID;
static jfieldID axisSourceFID;
static jfieldID xAxis_hasVectorValueFID;
static jfieldID xAxis_hasSteps120ValueFID;
static jfieldID xAxis_hasStopEventFID;
static jfieldID xAxis_vectorTimestampFID;
static jfieldID xAxis_vectorValueFID;
static jfieldID xAxis_steps120ValueFID;
static jfieldID xAxis_stopEventTimestampFID;
static jfieldID yAxis_hasVectorValueFID;
static jfieldID yAxis_hasSteps120ValueFID;
static jfieldID yAxis_hasStopEventFID;
static jfieldID yAxis_vectorTimestampFID;
static jfieldID yAxis_vectorValueFID;
static jfieldID yAxis_steps120ValueFID;
static jfieldID yAxis_stopEventTimestampFID;

static jmethodID handleWaylandLogMID;
static jmethodID handleProtocolErrorMID;
static jmethodID dispatchKeyboardKeyEventMID;
static jmethodID dispatchKeyboardModifiersEventMID;
static jmethodID dispatchKeyboardEnterEventMID;
static jmethodID dispatchKeyboardLeaveEventMID;
static jmethodID dispatchRelativePointerEventMID;
static jmethodID dispatchPinchBeginEventMID;
static jmethodID dispatchPinchUpdateEventMID;
static jmethodID dispatchPinchEndEventMID;
static jmethodID dispatchHoldBeginEventMID;
static jmethodID dispatchHoldEndEventMID;
static jfieldID enablePinchAsCtrlWheelFID;
static jfieldID enableKineticScrollingFID;
static jmethodID handleToplevelIconSizeMID;

static jmethodID isNativeInputMethodSupportEnabledMID;

static jclass runnableClass;
static jmethodID runnableRunMID;

static jclass stringClass;
static jmethodID stringBytesEncodingConstructorMID;
static jmethodID stringGetBytesMID;
static jobject standardCharsetsUTF8;

static jclass throwableClass;
static jmethodID throwableAddSuppressedMID;

JNIEnv *getEnv() {
    JNIEnv *env;
    // assuming we're always called from a Java thread
    (*jvm)->GetEnv(jvm, (void**)&env, JNI_VERSION_1_2);
    return env;
}

static void xdg_wm_base_ping(void *data, struct xdg_wm_base *xdg_wm_base, uint32_t serial) {
    xdg_wm_base_pong(xdg_wm_base, serial);
}

static const struct xdg_wm_base_listener xdg_wm_base_listener = {
        .ping = xdg_wm_base_ping,
};

/**
 * Accumulates all pointer events between two frame events.
 */
struct pointer_event_cumulative {
    bool has_enter_event         : 1;
    bool has_leave_event         : 1;
    bool has_motion_event        : 1;
    bool has_button_event        : 1;
    bool has_axis_source_event   : 1;

    // timestamp of the latest received timestamped event (i.e. motion, button, axis, axis_stop) in the frame
    uint32_t   latest_time;
    uint32_t   serial;
    struct wl_surface* surface;

    // wl_pointer::enter or wl_pointer::motion
    wl_fixed_t surface_x;
    wl_fixed_t surface_y;

    // wl_pointer::motion
    uint32_t   motion_time;

    // wl_pointer::button
    uint32_t   button_time;
    uint32_t   button;
    uint32_t   button_state;

    struct {
        // wl_pointer::axis
        bool has_vector_value   : 1;
        // wl_pointer::axis_discrete or wl_pointer::axis_value120
        bool has_steps120_value : 1;
        // wl_pointer::axis_stop
        bool has_stop_event     : 1;

        // wl_pointer::axis
        uint32_t   vector_timestamp;
        wl_fixed_t vector_value;

        // wl_pointer::axis_discrete or wl_pointer::axis_value120
        // In the former case, the value is multiplied by 120 for compatibility with wl_pointer::axis_value120
        int32_t    steps120_value;

        // time parameter of wl_pointer::axis_stop
        uint32_t stop_time;
    } axes[2];
    uint32_t axis_source;
};

struct pointer_event_cumulative pointer_event;

static void
wl_pointer_enter(void *data, struct wl_pointer *wl_pointer,
                 uint32_t serial, struct wl_surface *surface,
                 wl_fixed_t surface_x, wl_fixed_t surface_y)
{
    pointer_event.has_enter_event = true;
    pointer_event.serial          = serial;
    pointer_event.surface         = surface;
    pointer_event.surface_x       = surface_x,
    pointer_event.surface_y       = surface_y;
}

static void
wl_pointer_leave(void *data, struct wl_pointer *wl_pointer,
                 uint32_t serial, struct wl_surface *surface)
{
    pointer_event.has_leave_event = true;
    pointer_event.serial          = serial;
    pointer_event.surface         = surface;
}

static void
wl_pointer_motion(void *data, struct wl_pointer *wl_pointer, uint32_t time,
                  wl_fixed_t surface_x, wl_fixed_t surface_y)
{
    pointer_event.has_motion_event = true;
    pointer_event.latest_time      = time;
    pointer_event.motion_time      = time;
    pointer_event.surface_x        = surface_x,
    pointer_event.surface_y        = surface_y;
}

static void
wl_pointer_button(void *data, struct wl_pointer *wl_pointer, uint32_t serial,
                  uint32_t time, uint32_t button, uint32_t state)
{
    pointer_event.has_button_event = true;
    pointer_event.latest_time      = time;
    pointer_event.serial           = serial;
    pointer_event.button_time      = time;
    pointer_event.button           = button,
    pointer_event.button_state     = state;
}

static void
wl_pointer_axis(void *data, struct wl_pointer *wl_pointer, uint32_t time,
                uint32_t axis, wl_fixed_t value)
{
    if ( axis >= sizeof(pointer_event.axes)/sizeof(pointer_event.axes[0]) ) {
        assert(axis < sizeof(pointer_event.axes) / sizeof(pointer_event.axes[0]));
        return;
    }

    pointer_event.axes[axis].has_vector_value = true;
    pointer_event.latest_time                 = time;
    pointer_event.axes[axis].vector_timestamp = time;
    pointer_event.axes[axis].vector_value    += value;
}

static void
wl_pointer_axis_source(void *data, struct wl_pointer *wl_pointer,
                       uint32_t axis_source)
{
    pointer_event.has_axis_source_event = true;
    pointer_event.axis_source           = axis_source;
}

static void
wl_pointer_axis_stop(void *data, struct wl_pointer *wl_pointer,
                     uint32_t time, uint32_t axis)
{
    if ( axis >= sizeof(pointer_event.axes)/sizeof(pointer_event.axes[0]) ) {
        assert(axis < sizeof(pointer_event.axes) / sizeof(pointer_event.axes[0]));
        return;
    }

    pointer_event.axes[axis].has_stop_event = true;
    pointer_event.latest_time               = time;
    pointer_event.axes[axis].stop_time      = time;
}

static void
wl_pointer_axis_discrete(void *data, struct wl_pointer *wl_pointer,
                         uint32_t axis, int32_t discrete)
{
    if ( axis >= sizeof(pointer_event.axes)/sizeof(pointer_event.axes[0]) ) {
        assert(axis < sizeof(pointer_event.axes) / sizeof(pointer_event.axes[0]));
        return;
    }

    // wl_pointer::axis_discrete event is deprecated with wl_pointer version 8 - this event is not sent to clients
    //   supporting version 8 or later.
    // It's just an additional check to work around possible bugs in compositors when they send both
    //   wl_pointer::axis_discrete and wl_pointer::axis_value120 events within the same frame.
    // In this case wl_pointer::axis_value120 would be preferred.
    if (!pointer_event.axes[axis].has_steps120_value) {
        pointer_event.axes[axis].has_steps120_value = true;
        pointer_event.axes[axis].steps120_value     = discrete * 120;
    }
}

static void
wl_pointer_axis_value120(void *data, struct wl_pointer *wl_pointer,
                         uint32_t axis, int32_t value120)
{
    if ( axis >= sizeof(pointer_event.axes)/sizeof(pointer_event.axes[0]) ) {
        assert(axis < sizeof(pointer_event.axes) / sizeof(pointer_event.axes[0]));
        return;
    }

    pointer_event.axes[axis].has_steps120_value = true;
    pointer_event.axes[axis].steps120_value     = value120;
}

static inline void
resetPointerEvent(struct pointer_event_cumulative *e)
{
    memset(e, 0, sizeof(struct pointer_event_cumulative));
}

static void
fillJavaPointerEvent(JNIEnv* env, jobject pointerEventRef)
{
    (*env)->SetBooleanField(env, pointerEventRef, hasEnterEventFID, pointer_event.has_enter_event);
    (*env)->SetBooleanField(env, pointerEventRef, hasLeaveEventFID, pointer_event.has_leave_event);
    (*env)->SetBooleanField(env, pointerEventRef, hasMotionEventFID, pointer_event.has_motion_event);
    (*env)->SetBooleanField(env, pointerEventRef, hasButtonEventFID, pointer_event.has_button_event);
    (*env)->SetBooleanField(env, pointerEventRef, hasAxisSourceEventFID, pointer_event.has_axis_source_event);

    (*env)->SetLongField(env, pointerEventRef, surfaceFID, (long)pointer_event.surface);
    (*env)->SetLongField(env, pointerEventRef, serialFID, pointer_event.serial);
    (*env)->SetLongField(env, pointerEventRef, latestTimestampFID, pointer_event.latest_time);

    (*env)->SetIntField(env, pointerEventRef, surfaceXFID, wl_fixed_to_int(pointer_event.surface_x));
    (*env)->SetIntField(env, pointerEventRef, surfaceYFID, wl_fixed_to_int(pointer_event.surface_y));

    (*env)->SetLongField(env, pointerEventRef, motionTimestampFID, pointer_event.motion_time);

    (*env)->SetLongField(env, pointerEventRef, buttonTimestampFID, pointer_event.button_time);
    (*env)->SetIntField(env, pointerEventRef, buttonCodeFID, (jint)pointer_event.button);
    (*env)->SetBooleanField(env, pointerEventRef, isButtonPressedFID,
                            (pointer_event.button_state == WL_POINTER_BUTTON_STATE_PRESSED));

    (*env)->SetIntField(env, pointerEventRef, axisSourceFID, (jint)pointer_event.axis_source);

    (*env)->SetBooleanField(env, pointerEventRef, xAxis_hasVectorValueFID,   pointer_event.axes[1].has_vector_value);
    (*env)->SetBooleanField(env, pointerEventRef, xAxis_hasSteps120ValueFID, pointer_event.axes[1].has_steps120_value);
    (*env)->SetBooleanField(env, pointerEventRef, xAxis_hasStopEventFID,     pointer_event.axes[1].has_stop_event);
    (*env)->SetLongField   (env, pointerEventRef, xAxis_vectorTimestampFID,  pointer_event.axes[1].vector_timestamp);
    (*env)->SetDoubleField (env, pointerEventRef, xAxis_vectorValueFID,      wl_fixed_to_double(pointer_event.axes[1].vector_value));
    (*env)->SetIntField    (env, pointerEventRef, xAxis_steps120ValueFID,    pointer_event.axes[1].steps120_value);
    (*env)->SetLongField   (env, pointerEventRef, xAxis_stopEventTimestampFID, pointer_event.axes[1].stop_time);

    (*env)->SetBooleanField(env, pointerEventRef, yAxis_hasVectorValueFID,   pointer_event.axes[0].has_vector_value);
    (*env)->SetBooleanField(env, pointerEventRef, yAxis_hasSteps120ValueFID, pointer_event.axes[0].has_steps120_value);
    (*env)->SetBooleanField(env, pointerEventRef, yAxis_hasStopEventFID,     pointer_event.axes[0].has_stop_event);
    (*env)->SetLongField   (env, pointerEventRef, yAxis_vectorTimestampFID,  pointer_event.axes[0].vector_timestamp);
    (*env)->SetDoubleField (env, pointerEventRef, yAxis_vectorValueFID,      wl_fixed_to_double(pointer_event.axes[0].vector_value));
    (*env)->SetIntField    (env, pointerEventRef, yAxis_steps120ValueFID,    pointer_event.axes[0].steps120_value);
    (*env)->SetLongField   (env, pointerEventRef, yAxis_stopEventTimestampFID, pointer_event.axes[0].stop_time);
}

static void
wl_pointer_frame(void *data, struct wl_pointer *wl_pointer)
{
    J2dTrace(J2D_TRACE_INFO, "WLToolkit: pointer_frame event for surface %p\n", wl_pointer);

    JNIEnv* env = getEnv();
    jobject pointerEventRef = (*env)->CallStaticObjectMethod(env,
                                                             pointerEventClass,
                                                             pointerEventFactoryMID);
    if (wlListenerCheckException(env)) {
        goto finally;
    }

    fillJavaPointerEvent(env, pointerEventRef);
    (*env)->CallStaticVoidMethod(env,
                                 tkClass,
                                 dispatchPointerEventMID,
                                 pointerEventRef);
    if (wlListenerCheckException(env)) {
        goto finally;
    }

finally:
    resetPointerEvent(&pointer_event);
}

static const struct wl_pointer_listener wl_pointer_listener = {
        .enter         = wl_pointer_enter,
        .leave         = wl_pointer_leave,
        .motion        = wl_pointer_motion,
        .button        = wl_pointer_button,
        .axis          = wl_pointer_axis,
        .frame         = wl_pointer_frame,
        .axis_source   = wl_pointer_axis_source,
        .axis_stop     = wl_pointer_axis_stop,
        .axis_discrete = wl_pointer_axis_discrete/*,
        This is only supported if the libwayland-client supports version 8 of the wl_pointer interface
        .axis_value120 = wl_pointer_axis_value120*/
};


static void
wl_keyboard_keymap(void *data, struct wl_keyboard *wl_keyboard, uint32_t format,
                   int32_t fd, uint32_t size)
{
    JNIEnv* env = getEnv();
    if (format != WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1) {
        wlListenerThrowInternalError(env, "wl_keyboard_keymap supplied unknown keymap format");
        return;
    }

    char *serializedKeymap = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
    if (serializedKeymap == MAP_FAILED) {
        wlListenerThrowInternalError(env, "wl_keyboard_keymap: failed to memory-map keymap");
        return;
    }

    wlSetKeymap(serializedKeymap);

    munmap(serializedKeymap, size);
    close(fd);
}

static void
wl_keyboard_enter(void *data, struct wl_keyboard *wl_keyboard,
                  uint32_t serial, struct wl_surface *surface, struct wl_array *keys)
{
    JNIEnv* env = getEnv();
    (*env)->CallStaticVoidMethod(env,
                                 tkClass,
                                 dispatchKeyboardEnterEventMID,
                                 serial, jlong_to_ptr(surface));
    wlListenerCheckException(env);
}

static void
wl_keyboard_key(void *data, struct wl_keyboard *wl_keyboard,
                uint32_t serial, uint32_t time, uint32_t keycode, uint32_t state)
{
    wlSetKeyState(serial, time, keycode, state ? true : false);
}

static void
wl_keyboard_leave(void *data, struct wl_keyboard *wl_keyboard,
                  uint32_t serial, struct wl_surface *surface)
{
    JNIEnv* env = getEnv();
    wlHandleKeyboardLeave();
    (*env)->CallStaticVoidMethod(env,
                                 tkClass,
                                 dispatchKeyboardLeaveEventMID,
                                 serial,
                                 jlong_to_ptr(surface));
    wlListenerCheckException(env);
}

static void
wl_keyboard_modifiers(void *data, struct wl_keyboard *wl_keyboard,
                      uint32_t serial, uint32_t mods_depressed,
                      uint32_t mods_latched, uint32_t mods_locked,
                      uint32_t group)
{
    wlSetModifiers(mods_depressed, mods_latched, mods_locked, group);

    JNIEnv* env = getEnv();

    (*env)->CallStaticVoidMethod(env,
                                 tkClass,
                                 dispatchKeyboardModifiersEventMID,
                                 serial);
    wlListenerCheckException(env);
}

static void
wl_keyboard_repeat_info(void *data, struct wl_keyboard *wl_keyboard,
                        int32_t rate, int32_t delay)
{
    wlSetRepeatInfo(rate, delay);
}

void
wlPostKeyEvent(const struct WLKeyEvent* event)
{
    JNIEnv* env = getEnv();
    (*env)->CallStaticVoidMethod(
            env,
            tkClass,
            dispatchKeyboardKeyEventMID,
            event->serial,
            event->id,
            event->keyCode,
            event->keyLocation,
            event->rawCode,
            event->extendedKeyCode,
            event->keyChar,
            event->modifiers
    );
    wlListenerCheckException(env);
}

static const struct wl_keyboard_listener wl_keyboard_listener = {
        .enter       = wl_keyboard_enter,
        .leave       = wl_keyboard_leave,
        .keymap      = wl_keyboard_keymap,
        .modifiers   = wl_keyboard_modifiers,
        .repeat_info = wl_keyboard_repeat_info,
        .key         = wl_keyboard_key
};

static void
wl_relative_motion(void *data,
                   struct zwp_relative_pointer_v1 *zwp_relative_pointer_v1,
                   uint32_t utime_hi,
                   uint32_t utime_lo,
                   wl_fixed_t dx,
                   wl_fixed_t dy,
                   wl_fixed_t dx_unaccel,
                   wl_fixed_t dy_unaccel)
{
    double ddx = wl_fixed_to_double(dx);
    double ddy = wl_fixed_to_double(dy);
    JNIEnv* env = getEnv();

    (*env)->CallStaticVoidMethod(env,
                                 tkClass,
                                 dispatchRelativePointerEventMID,
                                 ddx, ddy);
    wlListenerCheckException(env);
}

static const struct zwp_relative_pointer_v1_listener relative_pointer_listener = {
    .relative_motion = wl_relative_motion
};

static void
pinch_gesture_begin(void *data, struct zwp_pointer_gesture_pinch_v1 *pinch,
                    uint32_t serial, uint32_t time, struct wl_surface *surface, uint32_t fingers)
{
    JNIEnv* env = getEnv();
    (*env)->CallStaticVoidMethod(env, tkClass, dispatchPinchBeginEventMID, ptr_to_jlong(surface), (jint)fingers);
    wlListenerCheckException(env);
}

static void
pinch_gesture_update(void *data, struct zwp_pointer_gesture_pinch_v1 *pinch,
                     uint32_t time, wl_fixed_t dx, wl_fixed_t dy, wl_fixed_t scale, wl_fixed_t rotation)
{
    JNIEnv* env = getEnv();
    (*env)->CallStaticVoidMethod(env, tkClass, dispatchPinchUpdateEventMID, wl_fixed_to_double(scale));
    wlListenerCheckException(env);
}

static void
pinch_gesture_end(void *data, struct zwp_pointer_gesture_pinch_v1 *pinch,
                  uint32_t serial, uint32_t time, int32_t cancelled)
{
    JNIEnv* env = getEnv();
    (*env)->CallStaticVoidMethod(env, tkClass, dispatchPinchEndEventMID);
    wlListenerCheckException(env);
}

static const struct zwp_pointer_gesture_pinch_v1_listener pinch_gesture_listener = {
    .begin  = pinch_gesture_begin,
    .update = pinch_gesture_update,
    .end    = pinch_gesture_end
};

#ifdef ZWP_POINTER_GESTURES_V1_GET_HOLD_GESTURE_SINCE_VERSION
static void
hold_gesture_begin(void *data, struct zwp_pointer_gesture_hold_v1 *hold,
                   uint32_t serial, uint32_t time, struct wl_surface *surface, uint32_t fingers)
{
    JNIEnv* env = getEnv();
    (*env)->CallStaticVoidMethod(env, tkClass, dispatchHoldBeginEventMID, (jint)fingers);
    wlListenerCheckException(env);
}

static void
hold_gesture_end(void *data, struct zwp_pointer_gesture_hold_v1 *hold,
                 uint32_t serial, uint32_t time, int32_t cancelled)
{
    JNIEnv* env = getEnv();
    (*env)->CallStaticVoidMethod(env, tkClass, dispatchHoldEndEventMID, (jboolean)(cancelled != 0));
    wlListenerCheckException(env);
}

static const struct zwp_pointer_gesture_hold_v1_listener hold_gesture_listener = {
    .begin = hold_gesture_begin,
    .end   = hold_gesture_end
};
#endif

static void ensurePointerDerivedObjectsAreCreated() {
    if (wl_pointer == NULL) return;

    if (relative_pointer == NULL && relative_pointer_manager != NULL) {
        relative_pointer = zwp_relative_pointer_manager_v1_get_relative_pointer(relative_pointer_manager, wl_pointer);
        if (relative_pointer != NULL) {
            zwp_relative_pointer_v1_add_listener(relative_pointer, &relative_pointer_listener, NULL);
        }
    }
    if (cursor_shape_device == NULL && wp_cursor_shape_manager != NULL) {
        cursor_shape_device = wp_cursor_shape_manager_v1_get_pointer(wp_cursor_shape_manager, wl_pointer);
    }
    JNIEnv* env = getEnv();
    assert(env != NULL);
    if (pointer_gesture_pinch == NULL && pointer_gestures != NULL && (*env)->GetStaticBooleanField(env, tkClass, enablePinchAsCtrlWheelFID)) {
        pointer_gesture_pinch = zwp_pointer_gestures_v1_get_pinch_gesture(pointer_gestures, wl_pointer);
        if (pointer_gesture_pinch != NULL) {
            zwp_pointer_gesture_pinch_v1_add_listener(pointer_gesture_pinch, &pinch_gesture_listener, NULL);
        }
    }
#ifdef ZWP_POINTER_GESTURES_V1_GET_HOLD_GESTURE_SINCE_VERSION
    if (pointer_gesture_hold == NULL && pointer_gestures != NULL && (*env)->GetStaticBooleanField(env, tkClass, enableKineticScrollingFID) &&
            zwp_pointer_gestures_v1_get_version(pointer_gestures) >= ZWP_POINTER_GESTURES_V1_GET_HOLD_GESTURE_SINCE_VERSION) {
        pointer_gesture_hold = zwp_pointer_gestures_v1_get_hold_gesture(pointer_gestures, wl_pointer);
        if (pointer_gesture_hold != NULL) {
            zwp_pointer_gesture_hold_v1_add_listener(pointer_gesture_hold, &hold_gesture_listener, NULL);
        }
    }
#endif
}

static void
wl_seat_capabilities(void *data, struct wl_seat *wl_seat, uint32_t capabilities)
{
    const bool has_pointer  = capabilities & WL_SEAT_CAPABILITY_POINTER;
    const bool has_keyboard = capabilities & WL_SEAT_CAPABILITY_KEYBOARD;

    if (has_pointer && wl_pointer == NULL) {
        wl_pointer = wl_seat_get_pointer(wl_seat);
        if (wl_pointer != NULL) {
            wl_pointer_add_listener(wl_pointer, &wl_pointer_listener, NULL);
            ensurePointerDerivedObjectsAreCreated();
        }
    } else if (!has_pointer && wl_pointer != NULL) {
#ifdef ZWP_POINTER_GESTURES_V1_GET_HOLD_GESTURE_SINCE_VERSION
        if (pointer_gesture_hold != NULL) {
            zwp_pointer_gesture_hold_v1_destroy(pointer_gesture_hold);
            pointer_gesture_hold = NULL;
        }
#endif
        if (pointer_gesture_pinch != NULL) {
            zwp_pointer_gesture_pinch_v1_destroy(pointer_gesture_pinch);
            pointer_gesture_pinch = NULL;
        }
        if (cursor_shape_device != NULL) {
            wp_cursor_shape_device_v1_destroy(cursor_shape_device);
            cursor_shape_device = NULL;
        }
        if (relative_pointer != NULL) {
            zwp_relative_pointer_v1_destroy(relative_pointer);
            relative_pointer = NULL;
        }
        wl_pointer_release(wl_pointer);
        wl_pointer = NULL;
    }

    if (has_keyboard && wl_keyboard == NULL) {
        wl_keyboard = wl_seat_get_keyboard(wl_seat);
        if (wl_keyboard != NULL) {
            wl_keyboard_add_listener(wl_keyboard, &wl_keyboard_listener, NULL);
        }
    } else if (!has_keyboard && wl_keyboard != NULL) {
        wl_keyboard_release(wl_keyboard);
        wl_keyboard = NULL;
    }
}

static void
wl_seat_name(void *data, struct wl_seat *wl_seat, const char *name)
{
    J2dTrace(J2D_TRACE_INFO, "WLToolkit: seat name '%s'\n", name);
}

static void
display_sync_callback(void *data,
                      struct wl_callback *callback,
                      uint32_t time) {
    num_of_outstanding_sync--;
    wl_callback_destroy(callback);
}

static const struct wl_callback_listener display_sync_listener = {
        .done = display_sync_callback
};

static void
process_new_listener_before_end_of_init() {
    // "The sync request asks the server to emit the 'done' event on the returned
    // wl_callback object. Since requests are handled in-order and events
    // are delivered in-order, this can be used as a barrier to ensure all previous
    // requests and the resulting events have been handled."
    struct wl_callback *callback = wl_display_sync(wl_display);
    if (callback == NULL) return;

    wl_callback_add_listener(callback,
                             &display_sync_listener,
                             callback);
    num_of_outstanding_sync++;
}

static const struct wl_seat_listener wl_seat_listener = {
        .capabilities = wl_seat_capabilities,
        .name = wl_seat_name
};

static void
xdg_toplevel_icon_manager_icon_size(void *data,
                                    struct xdg_toplevel_icon_manager_v1 *xdg_toplevel_icon_manager_v1,
                                    int32_t size)
{
    (void)data;
    (void)xdg_toplevel_icon_manager_v1;
    JNIEnv* env = getEnv();
    if (env == NULL) {
        return;
    }

    (*env)->CallStaticVoidMethod(env, tkClass, handleToplevelIconSizeMID, size);
    wlListenerCheckException(env);
}

static void
xdg_toplevel_icon_manager_icon_size_done(void *data,
                                         struct xdg_toplevel_icon_manager_v1 *xdg_toplevel_icon_manager_v1)
{
    (void)data;
    (void)xdg_toplevel_icon_manager_v1;
    waiting_for_xdg_toplevel_icon_manager_done = false;
}

static const struct xdg_toplevel_icon_manager_v1_listener xdg_toplevel_icon_manager_v1_listener = {
    .icon_size = xdg_toplevel_icon_manager_icon_size,
    .done = xdg_toplevel_icon_manager_icon_size_done,
};


static bool isNativeInputMethodSupportEnabled(void) {
    // NB: make sure this default value is synchronized with the one used in
    //     sun.awt.wl.WLToolkit#obtainWhetherToEnableNativeIMSupport
    const bool deflt = true;
    JNIEnv * const env = getEnv();
    jboolean upcallResult;

    if (env == NULL) {
        return deflt;
    }

    upcallResult = (*env)->CallStaticBooleanMethod(env, tkClass, isNativeInputMethodSupportEnabledMID);
    if ((*env)->ExceptionCheck(env) == JNI_TRUE) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        return deflt;
    }

    return (upcallResult == JNI_TRUE) ? true : false;
}


static void
registry_global(void *data, struct wl_registry *wl_registry,
                uint32_t name, const char *interface, uint32_t version)
{
    if (strcmp(interface, wl_shm_interface.name) == 0) {
        wl_shm = wl_registry_bind( wl_registry, name, &wl_shm_interface, 1);
    } else if (strcmp(interface, wl_compositor_interface.name) == 0) {
#if WL_SURFACE_OFFSET_SINCE_VERSION >= 5
        uint32_t chosen_version = (version >= 5) ? 5 : 4;
#else
        uint32_t chosen_version = 4;
#endif
        wl_compositor = wl_registry_bind(wl_registry, name, &wl_compositor_interface, chosen_version);
    } else if (strcmp(interface, wl_subcompositor_interface.name) == 0) {
        wl_subcompositor = wl_registry_bind(wl_registry, name, &wl_subcompositor_interface, 1);
    } else if (strcmp(interface, xdg_wm_base_interface.name) == 0) {
        // Need version 3, but can work with version 1.
        // The version will be checked at the point of use.
        int wm_base_version = MIN(3, version);
        xdg_wm_base = wl_registry_bind(wl_registry, name, &xdg_wm_base_interface, wm_base_version);
        if (xdg_wm_base != NULL) {
            xdg_wm_base_add_listener(xdg_wm_base, &xdg_wm_base_listener, NULL);
        }
    } else if (strcmp(interface, wl_seat_interface.name) == 0) {
        wl_seat = wl_registry_bind(wl_registry, name, &wl_seat_interface, 5);
        if (wl_seat != NULL) {
            wl_seat_add_listener(wl_seat, &wl_seat_listener, NULL);
            process_new_listener_before_end_of_init();
        }
    } else if (strcmp(interface, xdg_activation_v1_interface.name) == 0) {
        xdg_activation_v1 = wl_registry_bind(wl_registry, name, &xdg_activation_v1_interface, 1);
    }
    else if (strcmp(interface, zwp_relative_pointer_manager_v1_interface.name) == 0) {
        relative_pointer_manager = wl_registry_bind(wl_registry, name, &zwp_relative_pointer_manager_v1_interface, 1);
        ensurePointerDerivedObjectsAreCreated(); // in case this is bound after wl_pointer creation
    }
    else if (strcmp(interface, zwp_pointer_gestures_v1_interface.name) == 0) {
        JNIEnv *env = getEnv();
        if (env != NULL
            && ((*env)->GetStaticBooleanField(env, tkClass, enablePinchAsCtrlWheelFID)
                || (*env)->GetStaticBooleanField(env, tkClass, enableKineticScrollingFID))) {
#ifdef ZWP_POINTER_GESTURES_V1_GET_HOLD_GESTURE_SINCE_VERSION
            // Hold gestures are needed for kinetic scrolling
            const uint32_t versionToBind =
                (*env)->GetStaticBooleanField(env, tkClass, enableKineticScrollingFID)
                    ? ZWP_POINTER_GESTURES_V1_GET_HOLD_GESTURE_SINCE_VERSION : 1;
#else
            // The protocol XML used at build time has no hold gestures; binding a newer version would be a client error
            const uint32_t versionToBind = 1;
#endif
            pointer_gestures = wl_registry_bind(
                wl_registry, name, &zwp_pointer_gestures_v1_interface, MIN(versionToBind, version));
            ensurePointerDerivedObjectsAreCreated(); // in case this is bound after wl_pointer creation
        }
    }
    else if (strcmp(interface, wl_data_device_manager_interface.name) == 0) {
      wl_ddm = wl_registry_bind(wl_registry, name,&wl_data_device_manager_interface, 3);
    } else if (strcmp(interface, zwp_primary_selection_device_manager_v1_interface.name) == 0) {
        zwp_selection_dm = wl_registry_bind(wl_registry, name, &zwp_primary_selection_device_manager_v1_interface, 1);
    } else if (strcmp(interface, wp_viewporter_interface.name) == 0) {
        wp_viewporter = wl_registry_bind(wl_registry, name, &wp_viewporter_interface, 1);
    } else if (strcmp(interface, wp_fractional_scale_manager_v1_interface.name) == 0) {
        wp_fractional_scale_manager = wl_registry_bind(wl_registry, name, &wp_fractional_scale_manager_v1_interface, 1);
    } else if (strcmp(interface, zxdg_output_manager_v1_interface.name) == 0) {
        uint32_t versionToBind = version >= 3 ? 3 : version;
        zxdg_output_manager_v1 = wl_registry_bind(wl_registry, name, &zxdg_output_manager_v1_interface, versionToBind);
    } else if (strcmp(interface, zwp_text_input_manager_v3_interface.name) == 0) {
        // If the requested version is higher than the provided one by the compositor,
        //   the event loop may shut down as soon as it gets launched (wl_display_dispatch will return -1),
        //   so let's protect from this since the component being obtained is not vital for work.
        const uint32_t versionToBind = 1;

        if (isNativeInputMethodSupportEnabled()) {
            if (versionToBind <= version) {
                zwp_text_input_manager = wl_registry_bind(wl_registry, name, &zwp_text_input_manager_v3_interface, versionToBind);
            }
        }
    } else if (strcmp(interface, zxdg_decoration_manager_v1_interface.name) == 0) {
        xdg_decoration_manager = wl_registry_bind(wl_registry, name, &zxdg_decoration_manager_v1_interface, 1);
    } else if (strcmp(interface, xdg_toplevel_icon_manager_v1_interface.name) == 0) {
        xdg_toplevel_icon_manager = wl_registry_bind(wl_registry, name, &xdg_toplevel_icon_manager_v1_interface, 1);
        if (xdg_toplevel_icon_manager != NULL) {
            waiting_for_xdg_toplevel_icon_manager_done = true;
            xdg_toplevel_icon_manager_v1_add_listener(xdg_toplevel_icon_manager, &xdg_toplevel_icon_manager_v1_listener, NULL);
        }
    } else if(strcmp(interface, wp_cursor_shape_manager_v1_interface.name) == 0) {
        wp_cursor_shape_manager = wl_registry_bind(wl_registry, name, &wp_cursor_shape_manager_v1_interface, 1);
        ensurePointerDerivedObjectsAreCreated(); // in case this is bound after wl_pointer creation
    } else if (strcmp(interface, ext_data_control_manager_v1_interface.name) == 0) {
        ext_data_control_manager = wl_registry_bind(wl_registry, name, &ext_data_control_manager_v1_interface, 1);
    }
}

static void
registry_global_remove(void *data, struct wl_registry *wl_registry, uint32_t name)
{
    // TODO: handle wl_seat removal
}

static const struct wl_registry_listener wl_registry_listener = {
        .global = registry_global,
        .global_remove = registry_global_remove,
};

static jboolean
initJavaRefs(JNIEnv *env, jclass clazz)
{
    CHECK_NULL_THROW_OOME_RETURN(env,
                                 tkClass = (jclass)(*env)->NewGlobalRef(env, clazz),
                                 "Allocation of a global reference to WLToolkit class failed",
                                 JNI_FALSE);

    CHECK_NULL_RETURN(awtLockMID = (*env)->GetStaticMethodID(env, tkClass,
                                                             "awtLock",
                                                             "()V"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(awtUnlockMID = (*env)->GetStaticMethodID(env, tkClass,
                                                             "awtUnlock",
                                                             "()V"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(awtWaitMID = (*env)->GetStaticMethodID(env, tkClass,
                                                             "awtLockWait",
                                                             "(J)V"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(awtNotifyMID = (*env)->GetStaticMethodID(env, tkClass,
                                                               "awtLockNotify",
                                                               "()V"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(awtNotifyAllMID = (*env)->GetStaticMethodID(env, tkClass,
                                                               "awtLockNotifyAll",
                                                               "()V"),
                      JNI_FALSE);

    awtLockInited = JNI_TRUE;

    CHECK_NULL_RETURN(dispatchPointerEventMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                          "dispatchPointerEvent",
                                                                          "(Lsun/awt/wl/WLPointerEvent;)V"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(handleToplevelIconSizeMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                            "handleToplevelIconSize",
                                                                            "(I)V"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(pointerEventClass = (*env)->FindClass(env,
                                                            "sun/awt/wl/WLPointerEvent"),
                      JNI_FALSE);

    CHECK_NULL_THROW_OOME_RETURN(env,
                                 pointerEventClass = (jclass)(*env)->NewGlobalRef(env, pointerEventClass),
                                 "Allocation of a global reference to PointerEvent class failed",
                                 JNI_FALSE);

    CHECK_NULL_RETURN(pointerEventFactoryMID = (*env)->GetStaticMethodID(env, pointerEventClass,
                                                                         "newInstance",
                                                                         "()Lsun/awt/wl/WLPointerEvent;"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(hasEnterEventFID = (*env)->GetFieldID(env, pointerEventClass, "has_enter_event", "Z"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(hasLeaveEventFID = (*env)->GetFieldID(env, pointerEventClass, "has_leave_event", "Z"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(hasMotionEventFID = (*env)->GetFieldID(env, pointerEventClass, "has_motion_event", "Z"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(hasButtonEventFID = (*env)->GetFieldID(env, pointerEventClass, "has_button_event", "Z"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(hasAxisSourceEventFID = (*env)->GetFieldID(env, pointerEventClass, "has_axis_source_event", "Z"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(serialFID = (*env)->GetFieldID(env, pointerEventClass, "serial", "J"), JNI_FALSE);
    CHECK_NULL_RETURN(surfaceFID = (*env)->GetFieldID(env, pointerEventClass, "surface", "J"), JNI_FALSE);
    CHECK_NULL_RETURN(latestTimestampFID = (*env)->GetFieldID(env, pointerEventClass, "latestTimestamp", "J"), JNI_FALSE);
    CHECK_NULL_RETURN(surfaceXFID = (*env)->GetFieldID(env, pointerEventClass, "surface_x", "I"), JNI_FALSE);
    CHECK_NULL_RETURN(surfaceYFID = (*env)->GetFieldID(env, pointerEventClass, "surface_y", "I"), JNI_FALSE);
    CHECK_NULL_RETURN(motionTimestampFID = (*env)->GetFieldID(env, pointerEventClass, "motionTimestamp", "J"), JNI_FALSE);
    CHECK_NULL_RETURN(buttonTimestampFID = (*env)->GetFieldID(env, pointerEventClass, "buttonTimestamp", "J"), JNI_FALSE);
    CHECK_NULL_RETURN(buttonCodeFID = (*env)->GetFieldID(env, pointerEventClass, "buttonCode", "I"), JNI_FALSE);
    CHECK_NULL_RETURN(isButtonPressedFID = (*env)->GetFieldID(env, pointerEventClass, "isButtonPressed", "Z"), JNI_FALSE);

    CHECK_NULL_RETURN(axisSourceFID = (*env)->GetFieldID(env, pointerEventClass, "axisSource", "I"), JNI_FALSE);

    CHECK_NULL_RETURN(xAxis_hasVectorValueFID = (*env)->GetFieldID(env, pointerEventClass, "xAxis_hasVectorValue", "Z"), JNI_FALSE);
    CHECK_NULL_RETURN(xAxis_hasSteps120ValueFID = (*env)->GetFieldID(env, pointerEventClass, "xAxis_hasSteps120Value", "Z"), JNI_FALSE);
    CHECK_NULL_RETURN(xAxis_hasStopEventFID = (*env)->GetFieldID(env, pointerEventClass, "xAxis_hasStopEvent", "Z"), JNI_FALSE);
    CHECK_NULL_RETURN(xAxis_vectorTimestampFID = (*env)->GetFieldID(env, pointerEventClass, "xAxis_vectorTimestamp", "J"), JNI_FALSE);
    CHECK_NULL_RETURN(xAxis_vectorValueFID = (*env)->GetFieldID(env, pointerEventClass, "xAxis_vectorValue", "D"), JNI_FALSE);
    CHECK_NULL_RETURN(xAxis_steps120ValueFID = (*env)->GetFieldID(env, pointerEventClass, "xAxis_steps120Value", "I"), JNI_FALSE);
    CHECK_NULL_RETURN(xAxis_stopEventTimestampFID = (*env)->GetFieldID(env, pointerEventClass, "xAxis_stopEventTimestamp", "J"), JNI_FALSE);

    CHECK_NULL_RETURN(yAxis_hasVectorValueFID = (*env)->GetFieldID(env, pointerEventClass, "yAxis_hasVectorValue", "Z"), JNI_FALSE);
    CHECK_NULL_RETURN(yAxis_hasSteps120ValueFID = (*env)->GetFieldID(env, pointerEventClass, "yAxis_hasSteps120Value", "Z"), JNI_FALSE);
    CHECK_NULL_RETURN(yAxis_hasStopEventFID = (*env)->GetFieldID(env, pointerEventClass, "yAxis_hasStopEvent", "Z"), JNI_FALSE);
    CHECK_NULL_RETURN(yAxis_vectorTimestampFID = (*env)->GetFieldID(env, pointerEventClass, "yAxis_vectorTimestamp", "J"), JNI_FALSE);
    CHECK_NULL_RETURN(yAxis_vectorValueFID = (*env)->GetFieldID(env, pointerEventClass, "yAxis_vectorValue", "D"), JNI_FALSE);
    CHECK_NULL_RETURN(yAxis_steps120ValueFID = (*env)->GetFieldID(env, pointerEventClass, "yAxis_steps120Value", "I"), JNI_FALSE);
    CHECK_NULL_RETURN(yAxis_stopEventTimestampFID = (*env)->GetFieldID(env, pointerEventClass, "yAxis_stopEventTimestamp", "J"), JNI_FALSE);

    CHECK_NULL_RETURN(handleWaylandLogMID = (*env)->GetStaticMethodID(env, tkClass, "handleWaylandLog", "(Ljava/lang/String;)V"), JNI_FALSE);
    CHECK_NULL_RETURN(handleProtocolErrorMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                              "handleProtocolError",
                                                                              "(Ljava/lang/String;IJ)V"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(dispatchKeyboardEnterEventMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                                "dispatchKeyboardEnterEvent",
                                                                                "(JJ)V"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(dispatchKeyboardLeaveEventMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                                "dispatchKeyboardLeaveEvent",
                                                                                "(JJ)V"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(dispatchKeyboardKeyEventMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                              "dispatchKeyboardKeyEvent",
                                                                              "(JIIIIICI)V"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(dispatchKeyboardModifiersEventMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                                    "dispatchKeyboardModifiersEvent",
                                                                                    "(J)V"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(dispatchRelativePointerEventMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                          "dispatchRelativePointerEvent",
                                                                          "(DD)V"),
                      JNI_FALSE);
    CHECK_NULL_RETURN(dispatchPinchBeginEventMID = (*env)->GetStaticMethodID(env, tkClass, "dispatchPinchBeginEvent", "(JI)V"), JNI_FALSE);
    CHECK_NULL_RETURN(dispatchPinchUpdateEventMID = (*env)->GetStaticMethodID(env, tkClass, "dispatchPinchUpdateEvent", "(D)V"), JNI_FALSE);
    CHECK_NULL_RETURN(dispatchPinchEndEventMID = (*env)->GetStaticMethodID(env, tkClass, "dispatchPinchEndEvent", "()V"), JNI_FALSE);
    CHECK_NULL_RETURN(dispatchHoldBeginEventMID = (*env)->GetStaticMethodID(env, tkClass, "dispatchHoldBeginEvent", "(I)V"), JNI_FALSE);
    CHECK_NULL_RETURN(dispatchHoldEndEventMID = (*env)->GetStaticMethodID(env, tkClass, "dispatchHoldEndEvent", "(Z)V"), JNI_FALSE);
    CHECK_NULL_RETURN(enablePinchAsCtrlWheelFID = (*env)->GetStaticFieldID(env, tkClass, "ENABLE_PINCH_AS_CTRL_WHEEL", "Z"), JNI_FALSE);
    CHECK_NULL_RETURN(enableKineticScrollingFID = (*env)->GetStaticFieldID(env, tkClass, "ENABLE_KINETIC_SCROLLING", "Z"), JNI_FALSE);

    CHECK_NULL_RETURN(isNativeInputMethodSupportEnabledMID = (*env)->GetStaticMethodID(env, tkClass,
                                                                                       "isNativeInputMethodSupportEnabled",
                                                                                       "()Z"),
                      JNI_FALSE);

    CHECK_NULL_RETURN(runnableClass = (*env)->FindClass(env, "java/lang/Runnable"), JNI_FALSE);
    CHECK_NULL_THROW_OOME_RETURN(env,
                                 runnableClass = (jclass)(*env)->NewGlobalRef(env, runnableClass),
                                 "Allocation of a global reference to java.lang.Runnable failed",
                                 JNI_FALSE);
    CHECK_NULL_RETURN(runnableRunMID = (*env)->GetMethodID(env, runnableClass, "run", "()V"), JNI_FALSE);

    CHECK_NULL_RETURN(stringClass = (*env)->FindClass(env, "java/lang/String"), JNI_FALSE);
    CHECK_NULL_THROW_OOME_RETURN(env, stringClass = (jclass)(*env)->NewGlobalRef(env, stringClass),
        "Allocation of a global reference to java.lang.String failed", JNI_FALSE);
    CHECK_NULL_RETURN(stringBytesEncodingConstructorMID = (*env)->GetMethodID(env, stringClass, "<init>", "([BLjava/nio/charset/Charset;)V"), JNI_FALSE);
    CHECK_NULL_RETURN(stringGetBytesMID = (*env)->GetMethodID(env, stringClass, "getBytes", "(Ljava/nio/charset/Charset;)[B"), JNI_FALSE);

    jclass standardCharsetsClass = NULL;
    jfieldID standardCharsetsUTF8FID = NULL;

    CHECK_NULL_RETURN(standardCharsetsClass = (*env)->FindClass(env, "java/nio/charset/StandardCharsets"), JNI_FALSE);
    CHECK_NULL_RETURN(standardCharsetsUTF8FID = (*env)->GetStaticFieldID(env, standardCharsetsClass, "UTF_8", "Ljava/nio/charset/Charset;"), JNI_FALSE);
    CHECK_NULL_RETURN(standardCharsetsUTF8 = (*env)->GetStaticObjectField(env, standardCharsetsClass, standardCharsetsUTF8FID), JNI_FALSE);
    CHECK_NULL_THROW_OOME_RETURN(env, standardCharsetsUTF8 = (*env)->NewGlobalRef(env, standardCharsetsUTF8),
        "Allocation of global reference to java.nio.charset.StandardCharsets.UTF_8 failed", JNI_FALSE);

    CHECK_NULL_RETURN(throwableClass = (*env)->FindClass(env, "java/lang/Throwable"), JNI_FALSE);
    CHECK_NULL_THROW_OOME_RETURN(env,
                                 throwableClass = (jclass)(*env)->NewGlobalRef(env, throwableClass),
                                 "Allocation of a global reference to java.lang.Throwable failed",
                                 JNI_FALSE);
    CHECK_NULL_RETURN(throwableAddSuppressedMID = (*env)->GetMethodID(env, throwableClass, "addSuppressed", "(Ljava/lang/Throwable;)V"), JNI_FALSE);

    jclass wlgeClass = (*env)->FindClass(env, "sun/awt/wl/WLGraphicsEnvironment");
    CHECK_NULL_RETURN(wlgeClass, JNI_FALSE);

    return JNI_TRUE;
}

// Reading cursor theme/size using 'gsettings' command line tool proved to be faster than initializing GTK and reading
// those values using corresponding GLib API (like e.g. com.sun.java.swing.plaf.gtk.GTKEngine.getSetting does). If GTK
// will be required by WLToolkit anyway due to some reason, this code would probably need to be removed.
static char*
readDesktopProperty(const char* name, char *output, int outputSize) {
#define CMD_PREFIX "gsettings get org.gnome.desktop.interface "
    char command[128] = CMD_PREFIX;
    strncat(command, name, sizeof(command) - sizeof(CMD_PREFIX));
    FILE *fd = popen(command, "r");
    if (!fd)
        return NULL;
    char *res = fgets(output, outputSize, fd);
    return pclose(fd) ? NULL : res;
}

struct wl_cursor_theme*
getCursorTheme(int scale) {
    if (cursor_themes[scale]) {
        return cursor_themes[scale];
    }

    char *theme_name;
    int theme_size = 0;
    char buffer[256];

    char *size_str = getenv("XCURSOR_SIZE");
    if (!size_str)
        size_str = readDesktopProperty("cursor-size", buffer, sizeof(buffer));
    if (size_str)
        theme_size = atoi(size_str);
    if (theme_size <= 0)
        theme_size = 24;

    theme_name = getenv("XCURSOR_THEME");
    if (!theme_name) {
        theme_name = readDesktopProperty("cursor-theme", buffer, sizeof(buffer));
        if (theme_name) {
            // drop surrounding quotes and trailing line break
            int len = strlen(theme_name);
            if (len > 2) {
                theme_name[len - 2] = 0;
                theme_name++;
            } else {
                theme_name = NULL;
            }
        }
    }

    if (scale >= MAX_CURSOR_SCALE) {
        J2dTrace(J2D_TRACE_ERROR, "WLToolkit: Reach the maximum scale for cursor theme\n");
        return NULL;
    }

    cursor_themes[scale] = wl_cursor_theme_load(theme_name, theme_size * scale, wl_shm);
    if (!cursor_themes[scale]) {
        J2dTrace(J2D_TRACE_ERROR, "WLToolkit: Failed to load cursor theme\n");
    }

    return cursor_themes[scale];
}

static void
finalizeInit(JNIEnv *env) {
    // NB: we are NOT on EDT here so shouldn't dispatch EDT-sensitive stuff
    while (num_of_outstanding_sync > 0 || waiting_for_xdg_toplevel_icon_manager_done) {
        // There are outstanding events that carry information essential for the toolkit
        // to be fully operational, such as, for example, the number of outputs.
        // Those events were subscribed to when handling globals in registry_global().
        // Now we let the server process those events and signal us that their corresponding
        // handlers have been executed by calling display_sync_callback() (see).
        if (wl_display_dispatch(wl_display) < 0) {
            JNU_ThrowByName(env, "java/awt/AWTError", "wl_display_dispatch() failed");
            return;
        }
    }
}

static void
checkInterfacesPresent(JNIEnv *env)
{
    // Check that all non-optional interfaces have been bound to and throw an appropriate error otherwise
    CHECK_WL_INTERFACE(wl_shm, "wl_shm");
    CHECK_WL_INTERFACE(wl_seat, "wl_seat");
    CHECK_WL_INTERFACE(wl_display, "wl_display");
    CHECK_WL_INTERFACE(wl_compositor, "wl_compositor");
    CHECK_WL_INTERFACE(xdg_wm_base, "xdg_wm_base");
    CHECK_WL_INTERFACE(wp_viewporter, "wp_viewporter");
    CHECK_WL_INTERFACE(wl_ddm, "wl_data_device_manager");
}

JNIEXPORT jlong JNICALL
Java_sun_awt_wl_WLDisplay_connect(JNIEnv *env, jobject obj)
{
    return ptr_to_jlong(wl_display_connect(NULL));
}

static void
libwaylandLoggingCallback(const char *fmt, va_list args)
{
    char buf[4096];
    vsnprintf(buf, sizeof buf, fmt, args);
    // NOTE: vsnprintf always null-terminates the buffer

    JNIEnv *env = getEnv();
    jstring message = wlUtf8ToJavaString(env, buf);
    if (!(*env)->ExceptionCheck(env)) {
        (*env)->CallStaticVoidMethod(env, tkClass, handleWaylandLogMID, message);
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        fprintf(stderr, "libwayland-client: %s", buf);
    }
    (*env)->DeleteLocalRef(env, message);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLToolkit_initLibwaylandLogging(JNIEnv *env, jclass clazz)
{
    wl_log_set_handler_client(libwaylandLoggingCallback);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLToolkit_initIDs(JNIEnv *env, jclass clazz)
{
    if (!initJavaRefs(env, clazz)) {
        JNU_ThrowInternalError(env, "Failed to find Wayland toolkit internal classes");
    }
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLToolkit_initDisplay(JNIEnv *env, jclass clazz, jlong displayPtr)
{
    assert (displayPtr != 0);
    wl_display = jlong_to_ptr(displayPtr);

    struct wl_registry *wl_registry = wl_display_get_registry(wl_display);
    if (wl_registry == NULL) {
        JNU_ThrowByName(env, "java/awt/AWTError", "Failed to obtain Wayland registry");
        return;
    }

    wl_registry_add_listener(wl_registry, &wl_registry_listener, NULL);
    // Process info about Wayland globals here; maybe register more handlers that
    // will have to be processed later in finalize_init().
    if (wl_display_roundtrip(wl_display) < 0) {
        JNU_ThrowByName(env, "java/awt/AWTError", "wl_display_roundtrip() failed");
    }
    if (wlRethrowPendingListenerException(env)) {
        return;
    }

    J2dTrace(J2D_TRACE_INFO, "WLToolkit: Connection to display(%p) established\n", wl_display);

    finalizeInit(env);
    if (wlRethrowPendingListenerException(env)) {
        return;
    }

    checkInterfacesPresent(env);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLToolkit_waitForSyncDuringInit(JNIEnv *env, jclass clazz)
{
    if (wl_display_dispatch(wl_display) < 0) {
        JNU_ThrowByName(env, "java/awt/AWTError", "wl_display_dispatch() failed");
    }
    wlRethrowPendingListenerException(env);
}

static bool
wlCheckProtocolError(JNIEnv *env)
{
    assert(env != NULL);
    if (errno != EPROTO) {
        return false;
    }

    const struct wl_interface *interface = NULL;
    uint32_t object_id = 0;
    uint32_t error_code = wl_display_get_protocol_error(wl_display, &interface, &object_id);

    jstring interfaceJavaString = NULL;
    if (interface != NULL) {
        interfaceJavaString = wlUtf8ToJavaString(env, interface->name);
        EXCEPTION_CLEAR(env);
    }

    // This will throw an exception
    (*env)->CallStaticVoidMethod(env, tkClass, handleProtocolErrorMID, interfaceJavaString, (jint)error_code, (jlong)object_id);
    bool result = (*env)->ExceptionCheck(env) == JNI_TRUE;

    if (interfaceJavaString != NULL) {
        (*env)->DeleteLocalRef(env, interfaceJavaString);
    }

    return result;
}

bool
wlListenerCheckException(JNIEnv *env)
{
    jthrowable exception = (*env)->ExceptionOccurred(env);
    if (exception == NULL) {
        return false;
    }

    // 'exception' is a local ref at this point, it's okay to call ExceptionClear
    (*env)->ExceptionClear(env);

    ++pendingListenerExceptionCount;
    if (pendingListenerExceptionCount > MAX_PENDING_LISTENER_EXCEPTIONS) {
        (*env)->DeleteLocalRef(env, exception);
        return true;
    }

    if (pendingListenerException == NULL) {
        pendingListenerException = (*env)->NewGlobalRef(env, exception);
    } else {
        (*env)->CallVoidMethod(env, pendingListenerException, throwableAddSuppressedMID, exception);
    }

    // Check if our handling code has thrown.
    // If it did, it's probably OOM or another serious error, nothing better to do other than log it.
    // Also log the underlying exception.
    bool hasException = (*env)->ExceptionCheck(env);
    if (hasException || pendingListenerException == NULL) {
        if (hasException) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
        (*env)->Throw(env, exception);
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }

    (*env)->DeleteLocalRef(env, exception);
    return true;
}

void
wlListenerThrowInternalError(JNIEnv *env, const char *message)
{
    JNU_ThrowInternalError(env, message);
    wlListenerCheckException(env);
}

jstring
wlUtf8ToJavaString(JNIEnv *env, const char *cstring)
{
    assert(env != NULL);
    if (cstring == NULL) {
        return NULL;
    }

    jbyteArray bytes = NULL;
    jstring result = NULL;

    size_t n = strlen(cstring);

    if (n > (size_t)INT32_MAX) {
        JNU_ThrowIllegalArgumentException(env, "Passed string is larger than INT32_MAX bytes");
        goto out;
    }

    bytes = (*env)->NewByteArray(env, (jint)n);
    if ((*env)->ExceptionCheck(env) || bytes == NULL) {
        goto out;
    }

    (*env)->SetByteArrayRegion(env, bytes, 0, (jint)n, (const jbyte*)cstring);
    if ((*env)->ExceptionCheck(env)) {
        // can't happen
        goto out;
    }

    result = (*env)->NewObject(env, stringClass, stringBytesEncodingConstructorMID, bytes, standardCharsetsUTF8);

out:
    if (bytes != NULL) {
        (*env)->DeleteLocalRef(env, bytes);
    }
    return result;
}

char *
wlJavaStringToUtf8(JNIEnv *env, jstring string)
{
    assert(env != NULL);
    if (string == NULL) {
        return NULL;
    }

    char *result = NULL;
    jbyteArray bytes = (*env)->CallObjectMethod(env, string, stringGetBytesMID, standardCharsetsUTF8);
    jint byteLength = 0;
    size_t n = 0;

    if ((*env)->ExceptionCheck(env) || bytes == NULL) {
        goto error;
    }

    byteLength = (*env)->GetArrayLength(env, bytes);
    assert(byteLength >= 0);
    n = (size_t)byteLength;

    result = malloc(n + 1);
    if (result == NULL) {
        JNU_ThrowOutOfMemoryError(env, "malloc() failed");
        goto error;
    }

    (*env)->GetByteArrayRegion(env, bytes, 0, byteLength, (jbyte*)result);
    if ((*env)->ExceptionCheck(env)) {
        // can't happen
        goto error;
    }

    result[n] = '\0';
    (*env)->DeleteLocalRef(env, bytes);
    return result;

error:
    free(result);
    if (bytes != NULL) {
        (*env)->DeleteLocalRef(env, bytes);
    }
    return NULL;
}

bool
wlRethrowPendingListenerException(JNIEnv *env)
{
    pendingListenerExceptionCount = 0;

    if (pendingListenerException == NULL) {
        return (*env)->ExceptionCheck(env);
    }

    jthrowable pending = pendingListenerException;
    pendingListenerException = NULL;

    jthrowable current = (*env)->ExceptionOccurred(env);

    if (current != NULL) {
        (*env)->ExceptionClear(env);
        (*env)->CallVoidMethod(env, current, throwableAddSuppressedMID, pending);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        (*env)->Throw(env, current);
        (*env)->DeleteLocalRef(env, current);
    } else {
        (*env)->Throw(env, pending);
    }

    (*env)->DeleteGlobalRef(env, pending);

    return true;
}

JNIEXPORT jboolean JNICALL
Java_sun_awt_wl_WLToolkit_isSSDAvailableImpl
  (JNIEnv *env, jobject cls)
{
    return xdg_decoration_manager != NULL;
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLToolkit_dispatchEventsOnEDT
  (JNIEnv *env, jobject obj)
{
    // Dispatch all the events on the display's default event queue.
    // The handlers of those events will be called from here, i.e. on EDT,
    // and therefore must not block indefinitely.
    if (wl_display_dispatch_pending(wl_display) == -1) {
        wlCheckProtocolError(env);
    }

    wlRethrowPendingListenerException(env);
}

/**
 * Waits for poll_timeout ms for an event on the Wayland server socket.
 * Returns -1 in case of error and 'revents' (see poll(2)) otherwise.
 */
static int
wlDisplayPoll(struct wl_display *display, int events, int poll_timeout)
{
    int rc = 0;
    struct pollfd pfd[1] = { {.fd = wl_display_get_fd(display), .events = events} };
    do {
        errno = 0;
        rc = poll(pfd, 1, poll_timeout);
    } while (rc == -1 && errno == EINTR);

    return rc == -1 ? -1 : (pfd[0].revents & 0xffff);
}

int
wlFlushToServer(JNIEnv *env)
{
    int rc = 0;

    while (true) {
        errno = 0;
        // From Wayland code: "if all data could not be written, errno will be set
        // to EAGAIN and -1 returned. In that case, use poll on the display
        // file descriptor to wait for it to become writable again."
        rc = wl_display_flush(wl_display);
        if (rc != -1 || errno != EAGAIN) {
            break;
        }

        rc = wlDisplayPoll(wl_display, POLLOUT, -1);
        if (rc == -1) {
            JNU_ThrowByName(env, "java/awt/AWTError", "Wayland display error polling out to the server");
            return sun_awt_wl_WLToolkit_READ_RESULT_ERROR;
        }
    }

    if (rc < 0 && wlCheckProtocolError(env)) {
        // an exception was thrown by wlCheckProtocolError
        return sun_awt_wl_WLToolkit_READ_RESULT_ERROR;
    }

    if (rc < 0 && errno != EPIPE) {
        JNU_ThrowByName(env, "java/awt/AWTError", "Wayland display error flushing data out to the server");
        return sun_awt_wl_WLToolkit_READ_RESULT_ERROR;
    }

    return 0;
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLToolkit_flushImpl
  (JNIEnv *env, jobject obj)
{
    (void) wlFlushToServer(env);
}

static void sync_callback_done(void *data, struct wl_callback *wl_callback, uint32_t callback_data)
{
    (void)callback_data;
    jobject callback = (jobject)data;
    JNIEnv *env = getEnv();
    if (env != NULL && callback != NULL) {
        (*env)->CallVoidMethod(env, callback, runnableRunMID);
        wlListenerCheckException(env);
        (*env)->DeleteGlobalRef(env, callback);
    }
    wl_callback_destroy(wl_callback);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLToolkit_syncCallbackImpl(JNIEnv *env, jclass tk, jobject callbackObj)
{
    (void)tk;

    struct wl_callback *wl_callback = wl_display_sync(wl_display);
    CHECK_NULL_THROW_OOME(env, wl_callback, "wl_display_sync()");

    callbackObj = (*env)->NewGlobalRef(env, callbackObj);
    if (callbackObj == NULL) {
        wl_callback_destroy(wl_callback);
        return;
    }

    static const struct wl_callback_listener listener = {
        .done = sync_callback_done,
    };
    wl_callback_add_listener(wl_callback, &listener, callbackObj);
}

JNIEXPORT jint JNICALL
Java_sun_awt_wl_WLToolkit_readEvents
  (JNIEnv *env, jobject obj)
{
    // NB: this method should be modeled after wl_display_dispatch_queue() from the Wayland code
    int rc = 0;

    // Check if there's anything in the default event queue already *and*
    // lock the queue for this thread.
    rc = wl_display_prepare_read(wl_display);
    if (rc != 0) {
        // There are existing events on the default queue
        return sun_awt_wl_WLToolkit_READ_RESULT_FINISHED_WITH_EVENTS;
    }

    rc = wlFlushToServer(env);
    if (rc != 0) {
        wl_display_cancel_read(wl_display);
        return sun_awt_wl_WLToolkit_READ_RESULT_ERROR;
    }

    // Wait for new data *from* the server.
    // Specify some timeout because otherwise 'flush' above that sends data
    // to the server will have to wait too long.
    rc = wlDisplayPoll(wl_display, POLLIN,
                         sun_awt_wl_WLToolkit_WAYLAND_DISPLAY_INTERACTION_TIMEOUT_MS);
    if (rc == -1) {
        wl_display_cancel_read(wl_display);
        JNU_ThrowByName(env, "java/awt/AWTError", "Wayland display error polling for data from the server");
        return sun_awt_wl_WLToolkit_READ_RESULT_ERROR;
    }

    const bool hasMoreData = (rc & POLLIN);
    if (!hasMoreData) {
        wl_display_cancel_read(wl_display);
        return sun_awt_wl_WLToolkit_READ_RESULT_FINISHED_NO_EVENTS;
    }

    // Read new data from Wayland and transform them into events
    // on the corresponding queues of the display.
    rc = wl_display_read_events(wl_display);
    if (rc == -1) { // display disconnect has likely happened
        return sun_awt_wl_WLToolkit_READ_RESULT_ERROR;
    }

    rc = wl_display_prepare_read(wl_display);
    if (rc != 0) {
        return sun_awt_wl_WLToolkit_READ_RESULT_FINISHED_WITH_EVENTS;
    } else {
        wl_display_cancel_read(wl_display);
        return sun_awt_wl_WLToolkit_READ_RESULT_FINISHED_NO_EVENTS;
    }
}

// Wait for a roundtrip in a separate queue.
// We can't use the default queue, because we're already holding awtLock at this point.
// Using a separate queue will only make sure that the *server* has produced events and put them in the respective queues,
// those events are not yet (and don't need to be) processed by JBR yet.
JNIEXPORT void JNICALL
Java_sun_awt_wl_WLToolkit_roundtripForSyncBeforePopupMap
  (JNIEnv *env, jclass clazz)
{
    struct wl_event_queue *queue = wl_display_create_queue(wl_display);
    if (queue == NULL) {
        return;
    }
    int rc = wl_display_roundtrip_queue(wl_display, queue);
    wl_event_queue_destroy(queue);
    if (rc < 0) {
        wlCheckProtocolError(env);
    }
}

JNIEXPORT jint JNICALL
DEF_JNI_OnLoad(JavaVM *vm, void *reserved)
{
    jvm = vm;

    return JNI_VERSION_1_2;
}


JNIEXPORT void JNICALL
Java_java_awt_Component_initIDs
  (JNIEnv *env, jclass cls)
{
}


JNIEXPORT void JNICALL
Java_java_awt_Container_initIDs
  (JNIEnv *env, jclass cls)
{

}


JNIEXPORT void JNICALL
Java_java_awt_Button_initIDs
  (JNIEnv *env, jclass cls)
{

}

JNIEXPORT void JNICALL
Java_java_awt_Scrollbar_initIDs
  (JNIEnv *env, jclass cls)
{

}


JNIEXPORT void JNICALL
Java_java_awt_Window_initIDs
  (JNIEnv *env, jclass cls)
{

}

JNIEXPORT void JNICALL
Java_java_awt_Frame_initIDs
  (JNIEnv *env, jclass cls)
{

}


JNIEXPORT void JNICALL
Java_java_awt_MenuComponent_initIDs(JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL Java_java_awt_MenuItem_initIDs
  (JNIEnv *env, jclass cls)
{
}


JNIEXPORT void JNICALL Java_java_awt_Menu_initIDs
  (JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL
Java_java_awt_TextArea_initIDs
  (JNIEnv *env, jclass cls)
{
}


JNIEXPORT void JNICALL
Java_java_awt_Checkbox_initIDs
  (JNIEnv *env, jclass cls)
{
}


JNIEXPORT void JNICALL Java_java_awt_ScrollPane_initIDs
  (JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL
Java_java_awt_TextField_initIDs
  (JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL Java_java_awt_Dialog_initIDs (JNIEnv *env, jclass cls)
{
}



/*
 * Class:     java_awt_TrayIcon
 * Method:    initIDs
 * Signature: ()V
 */
JNIEXPORT void JNICALL Java_java_awt_TrayIcon_initIDs(JNIEnv *env , jclass clazz)
{
}

JNIEXPORT void JNICALL
Java_java_awt_FileDialog_initIDs
  (JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL
Java_java_awt_AWTEvent_initIDs(JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL
Java_java_awt_Insets_initIDs(JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL
Java_java_awt_KeyboardFocusManager_initIDs
    (JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL
Java_java_awt_Font_initIDs(JNIEnv *env, jclass cls) {
}

JNIEXPORT void JNICALL
Java_java_awt_event_InputEvent_initIDs(JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL
Java_java_awt_event_KeyEvent_initIDs(JNIEnv *env, jclass cls)
{
}

JNIEXPORT void JNICALL
Java_java_awt_AWTEvent_nativeSetSource(JNIEnv *env, jobject self,
                                       jobject newSource)
{
}

JNIEXPORT void JNICALL
Java_java_awt_Event_initIDs(JNIEnv *env, jclass cls)
{
}


void awt_output_flush()
{
    wlFlushToServer(getEnv());
}

struct wl_shm_pool *CreateShmPool(size_t size, const char *name, void **data, int* poolFDPtr) {
    if (size <= 0)
        return NULL;
    int poolFD = AllocateSharedMemoryFile(size, name);
    if (poolFD < 0)
        return NULL;
    void *memPtr = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, poolFD, 0);
    if (memPtr == MAP_FAILED) {
        close(poolFD);
        return NULL;
    }
    *data = memPtr;
    struct wl_shm_pool *pool = wl_shm_create_pool(wl_shm, poolFD, size);
    if (poolFDPtr != NULL) {
        *poolFDPtr = poolFD;
    } else {
        close(poolFD);
    }
    return pool;
}

