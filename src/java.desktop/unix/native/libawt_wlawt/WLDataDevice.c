/*
 * Copyright (c) 2025, 2026, JetBrains s.r.o.. All rights reserved.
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

#include <assert.h>
#include <errno.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <pthread.h>
#include <poll.h>
#include <time.h>

#include "JNIUtilities.h"
#include "WLToolkit.h"
#include "sun_awt_wl_WLDataDevice.h"
#include "sun_awt_wl_WLDataSource.h"
#include "sun_awt_wl_WLDataOffer.h"
#include "wayland-client-protocol.h"

// Types

enum DataTransferProtocol
{
    DATA_TRANSFER_PROTOCOL_WAYLAND = sun_awt_wl_WLDataDevice_DATA_TRANSFER_PROTOCOL_WAYLAND,
    DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION = sun_awt_wl_WLDataDevice_DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION,
    DATA_TRANSFER_PROTOCOL_DATA_CONTROL = sun_awt_wl_WLDataDevice_DATA_TRANSFER_PROTOCOL_DATA_CONTROL,
};

enum ClipboardSelection
{
    CLIPBOARD_SELECTION_DEFAULT = sun_awt_wl_WLDataDevice_CLIPBOARD_SELECTION_DEFAULT,
    CLIPBOARD_SELECTION_PRIMARY = sun_awt_wl_WLDataDevice_CLIPBOARD_SELECTION_PRIMARY,
};

struct DataSource;
struct DataOffer;

// native part of WLDataDevice, one instance per seat
// seat's wl_data_device and zwp_primary_selection_device_v1 have user pointers to this struct
struct DataDevice
{
    // global reference to the corresponding WLDataDevice object
    // TODO: it's currently never destroyed, because WLDataDevice is never destroyed
    jobject javaObject;

    struct wl_event_queue *dataSourceQueue;
    struct wl_data_device *wlDataDevice;
    struct zwp_primary_selection_device_v1 *zwpPrimarySelectionDevice;
    struct ext_data_control_device_v1 *extDataControlDevice;

    pthread_mutex_t sourceDelMutex;
    struct DataSource* sourceDelQueue;

    pthread_mutex_t offerDelMutex;
    struct DataOffer* offerDelQueue;
};

// native part of WLDataSource, remains alive until WLDataSource.destroy() is called
// pointer to this structure is the wl_data_source's (zwp_primary_selection_source_v1's) user pointer
struct DataSource
{
    struct DataDevice* dataDevice;

    enum DataTransferProtocol protocol;
    // global reference to the corresponding WLDataSource object
    // destroyed in WLDataSource.destroy()
    jobject javaObject;

    union
    {
        void *anyPtr;

        struct wl_data_source *wlDataSource;
        struct zwp_primary_selection_source_v1 *zwpPrimarySelectionSource;
        struct ext_data_control_source_v1 *extDataControlSource;
    };

    struct wl_surface* dragIcon;
    struct wl_buffer* dragIconBuffer;

    struct DataSource* nextDel;
};

// native part of WLDataOffer, remains alive until WLDataOffer.destroy() is called
// pointer to this structure is the wl_data_offer's (zwp_primary_selection_offer_v1's) user pointer
struct DataOffer
{
    struct DataDevice* dataDevice;

    enum DataTransferProtocol protocol;
    // global reference to the corresponding WLDataOffer object
    // destroyed in WLDataOffer.destroy()
    jobject javaObject;

    union
    {
        void *anyPtr;

        struct wl_data_offer *wlDataOffer;
        struct zwp_primary_selection_offer_v1 *zwpPrimarySelectionOffer;
        struct ext_data_control_offer_v1 *extDataControlOffer;
    };

    struct DataOffer* nextDel;
};

// Java refs

static jclass wlDataOfferClass;
static jmethodID wlDataDeviceHandleDnDEnterMID;
static jmethodID wlDataDeviceHandleDnDLeaveMID;
static jmethodID wlDataDeviceHandleDnDMotionMID;
static jmethodID wlDataDeviceHandleDnDDropMID;
static jmethodID wlDataDeviceHandleSelectionMID;
static jmethodID wlDataSourceHandleTargetAcceptsMimeMID;
static jmethodID wlDataSourceHandleSendMID;
static jmethodID wlDataSourceHandleCancelledMID;
static jmethodID wlDataSourceHandleDnDDropPerformedMID;
static jmethodID wlDataSourceHandleDnDFinishedMID;
static jmethodID wlDataSourceHandleDnDActionMID;
static jmethodID wlDataOfferConstructorMID;
static jmethodID wlDataOfferHandleOfferMimeMID;
static jmethodID wlDataOfferHandleSourceActionsMID;
static jmethodID wlDataOfferHandleActionMID;

static bool
initJavaRefs(JNIEnv *env)
{
    jclass wlDataDeviceClass = NULL;
    jclass wlDataSourceClass = NULL;

    GET_CLASS_RETURN(wlDataDeviceClass, "sun/awt/wl/WLDataDevice", false);
    GET_CLASS_RETURN(wlDataSourceClass, "sun/awt/wl/WLDataSource", false);
    GET_CLASS_RETURN(wlDataOfferClass, "sun/awt/wl/WLDataOffer", false);

    GET_METHOD_RETURN(wlDataDeviceHandleDnDEnterMID, wlDataDeviceClass, "handleDnDEnter",
                      "(Lsun/awt/wl/WLDataOffer;JJDD)V", false);
    GET_METHOD_RETURN(wlDataDeviceHandleDnDLeaveMID, wlDataDeviceClass, "handleDnDLeave", "()V", false);
    GET_METHOD_RETURN(wlDataDeviceHandleDnDMotionMID, wlDataDeviceClass, "handleDnDMotion", "(JDD)V", false);
    GET_METHOD_RETURN(wlDataDeviceHandleDnDDropMID, wlDataDeviceClass, "handleDnDDrop", "()V", false);
    GET_METHOD_RETURN(wlDataDeviceHandleSelectionMID, wlDataDeviceClass, "handleSelection",
                      "(Lsun/awt/wl/WLDataOffer;II)V", false);
    GET_METHOD_RETURN(wlDataSourceHandleTargetAcceptsMimeMID, wlDataSourceClass, "handleTargetAcceptsMime",
                      "(Ljava/lang/String;)V", false);
    GET_METHOD_RETURN(wlDataSourceHandleSendMID, wlDataSourceClass, "handleSend", "(Ljava/lang/String;I)V", false);
    GET_METHOD_RETURN(wlDataSourceHandleCancelledMID, wlDataSourceClass, "handleCancelled", "()V", false);
    GET_METHOD_RETURN(wlDataSourceHandleDnDDropPerformedMID, wlDataSourceClass, "handleDnDDropPerformed", "()V",
                      false);
    GET_METHOD_RETURN(wlDataSourceHandleDnDFinishedMID, wlDataSourceClass, "handleDnDFinished", "()V", false);
    GET_METHOD_RETURN(wlDataSourceHandleDnDActionMID, wlDataSourceClass, "handleDnDAction", "(I)V", false);
    GET_METHOD_RETURN(wlDataOfferConstructorMID, wlDataOfferClass, "<init>", "(J)V", false);
    GET_METHOD_RETURN(wlDataOfferHandleOfferMimeMID, wlDataOfferClass, "handleOfferMime", "(Ljava/lang/String;)V",
                      false);
    GET_METHOD_RETURN(wlDataOfferHandleSourceActionsMID, wlDataOfferClass, "handleSourceActions", "(I)V", false);
    GET_METHOD_RETURN(wlDataOfferHandleActionMID, wlDataOfferClass, "handleAction", "(I)V", false);

    return true;
}

// Event handlers declarations

static void
wl_data_source_handle_target(void *user, struct wl_data_source *source, const char *mime);

static void
wl_data_source_handle_send(void *user, struct wl_data_source *source, const char *mime, int32_t fd);

static void
wl_data_source_handle_cancelled(void *user, struct wl_data_source *source);

static void
wl_data_source_handle_dnd_drop_performed(void *user, struct wl_data_source *source);

static void
wl_data_source_handle_dnd_finished(void *user, struct wl_data_source *source);

static void
wl_data_source_handle_action(void *user, struct wl_data_source *source, uint32_t action);

static const struct wl_data_source_listener wl_data_source_listener = {
        .target = wl_data_source_handle_target,
        .send = wl_data_source_handle_send,
        .cancelled = wl_data_source_handle_cancelled,
        .dnd_drop_performed = wl_data_source_handle_dnd_drop_performed,
        .dnd_finished = wl_data_source_handle_dnd_finished,
        .action = wl_data_source_handle_action,
};

static void
zwp_primary_selection_source_handle_send(void *user,
                                         struct zwp_primary_selection_source_v1 *source,
                                         const char *mime,
                                         int32_t fd);

static void
zwp_primary_selection_source_handle_cancelled(void *user, struct zwp_primary_selection_source_v1 *source);

static const struct zwp_primary_selection_source_v1_listener zwp_primary_selection_source_v1_listener = {
        .send = zwp_primary_selection_source_handle_send,
        .cancelled = zwp_primary_selection_source_handle_cancelled,
};

static void
ext_data_control_source_handle_send(void *user,
                                    struct ext_data_control_source_v1 *source,
                                    const char *mime,
                                    int32_t fd);

static void
ext_data_control_source_handle_cancelled(void *user,
                                         struct ext_data_control_source_v1 *source);

static const struct ext_data_control_source_v1_listener ext_data_control_source_listener = {
        .send = ext_data_control_source_handle_send,
        .cancelled = ext_data_control_source_handle_cancelled,
};

static void
wl_data_offer_handle_offer(void *user, struct wl_data_offer *offer, const char *mime);

static void
wl_data_offer_handle_source_actions(void *user, struct wl_data_offer *offer, uint32_t source_actions);

static void
wl_data_offer_handle_action(void *user, struct wl_data_offer *offer, uint32_t action);

static const struct wl_data_offer_listener wl_data_offer_listener = {
        .offer = wl_data_offer_handle_offer,
        .source_actions = wl_data_offer_handle_source_actions,
        .action = wl_data_offer_handle_action,
};

static void
zwp_primary_selection_offer_handle_offer(void *user, struct zwp_primary_selection_offer_v1 *offer, const char *mime);

static const struct zwp_primary_selection_offer_v1_listener zwp_primary_selection_offer_listener = {
        .offer = zwp_primary_selection_offer_handle_offer,
};

static void
ext_data_control_offer_handle_offer(void* user,
                                    struct ext_data_control_offer_v1 *offer,
                                    const char *mime);

static const struct ext_data_control_offer_v1_listener ext_data_control_offer_listener = {
        .offer = ext_data_control_offer_handle_offer,
};

static void
wl_data_device_handle_data_offer(void *user, struct wl_data_device *wl_data_device, struct wl_data_offer *id);

static void
wl_data_device_handle_enter(void *user,
                            struct wl_data_device *wl_data_device,
                            uint32_t serial,
                            struct wl_surface *surface,
                            wl_fixed_t x,
                            wl_fixed_t y,
                            struct wl_data_offer *id);

static void
wl_data_device_handle_leave(void *user, struct wl_data_device *wl_data_device);

static void
wl_data_device_handle_motion(
        void *user, struct wl_data_device *wl_data_device, uint32_t time, wl_fixed_t x, wl_fixed_t y);

static void
wl_data_device_handle_drop(void *user, struct wl_data_device *wl_data_device);

static void
wl_data_device_handle_selection(void *user, struct wl_data_device *wl_data_device, struct wl_data_offer *id);

static const struct wl_data_device_listener wl_data_device_listener = {
        .data_offer = wl_data_device_handle_data_offer,
        .enter = wl_data_device_handle_enter,
        .leave = wl_data_device_handle_leave,
        .motion = wl_data_device_handle_motion,
        .drop = wl_data_device_handle_drop,
        .selection = wl_data_device_handle_selection,
};

static void
zwp_primary_selection_device_handle_data_offer(void *user,
                                               struct zwp_primary_selection_device_v1 *device,
                                               struct zwp_primary_selection_offer_v1 *id);

static void
zwp_primary_selection_device_handle_selection(void *user,
                                              struct zwp_primary_selection_device_v1 *device,
                                              struct zwp_primary_selection_offer_v1 *id);

static const struct zwp_primary_selection_device_v1_listener zwp_primary_selection_device_listener = {
        .data_offer = zwp_primary_selection_device_handle_data_offer,
        .selection = zwp_primary_selection_device_handle_selection,
};

static void
ext_data_control_device_handle_data_offer(void *user,
                                          struct ext_data_control_device_v1 *device,
                                          struct ext_data_control_offer_v1 *offer);

static void
ext_data_control_device_handle_selection(void *user,
                                         struct ext_data_control_device_v1 *device,
                                         struct ext_data_control_offer_v1 *offer);

static void
ext_data_control_device_handle_finished(void *user,
                                        struct ext_data_control_device_v1 *device);

static void
ext_data_control_device_handle_primary_selection(void *user,
                                                 struct ext_data_control_device_v1 *device,
                                                 struct ext_data_control_offer_v1 *offer);

static const struct ext_data_control_device_v1_listener ext_data_control_device_listener = {
    .data_offer = ext_data_control_device_handle_data_offer,
    .selection = ext_data_control_device_handle_selection,
    .finished = ext_data_control_device_handle_finished,
    .primary_selection = ext_data_control_device_handle_primary_selection,
};

static void
DataSource_offer(const struct DataSource *source, const char *mime);

static void
DataSource_setDnDActions(const struct DataSource *source, uint32_t actions);

static void
DataSource_handleSend(struct DataSource *source, const char *mime, int fd);

static void
DataSource_handleCancelled(struct DataSource *source);

static struct DataOffer *
DataOffer_create(struct DataDevice *dataDevice, enum DataTransferProtocol protocol, void *waylandObject);

static void
DataOffer_receive(struct DataOffer *offer, const char *mime, int fd);

static void
DataOffer_accept(struct DataOffer *offer, uint32_t serial, const char *mime);

static void
DataOffer_finishDnD(struct DataOffer *offer);

static void
DataOffer_setDnDActions(struct DataOffer *offer, int dnd_actions, int preferred_action);

static void
DataOffer_callOfferHandler(struct DataOffer *offer, const char *mime);

static void
DataOffer_callSelectionHandler(struct DataDevice *dataDevice, struct DataOffer *offer,
                               enum DataTransferProtocol protocol,
                               enum ClipboardSelection selection);

// Implementation

static void
DataSource_offer(const struct DataSource *source, const char *mime)
{
    if (source->protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        wl_data_source_offer(source->wlDataSource, mime);
    } else if (source->protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION) {
        zwp_primary_selection_source_v1_offer(source->zwpPrimarySelectionSource, mime);
    } else if (source->protocol == DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
        ext_data_control_source_v1_offer(source->extDataControlSource, mime);
    }
}

static void
DataSource_setDnDActions(const struct DataSource *source, uint32_t actions)
{
    if (source->protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        wl_data_source_set_actions(source->wlDataSource, actions);
    }
}

static void
DataSource_handleSend(struct DataSource *source, const char *mime, int fd)
{
    assert(source != NULL);

    if (source->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    jstring mimeJavaString = wlUtf8ToJavaString(env, mime);
    if (wlListenerCheckException(env) || mimeJavaString == NULL) {
        return;
    }

    (*env)->CallVoidMethod(env, source->javaObject, wlDataSourceHandleSendMID, mimeJavaString, fd);
    wlListenerCheckException(env);
    (*env)->DeleteLocalRef(env, mimeJavaString);
}

static void
DataSource_handleCancelled(struct DataSource *source)
{
    assert(source != NULL);

    if (source->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    (*env)->CallVoidMethod(env, source->javaObject, wlDataSourceHandleCancelledMID);
    wlListenerCheckException(env);
}

static struct DataOffer *
DataOffer_create(struct DataDevice *dataDevice, enum DataTransferProtocol protocol, void *waylandObject)
{
    struct DataOffer *offer = calloc(1, sizeof(struct DataOffer));

    if (offer == NULL) {
        return NULL;
    }

    offer->dataDevice = dataDevice;

    JNIEnv *env = getEnv();
    assert(env != NULL);

    jobject obj = (*env)->NewObject(env, wlDataOfferClass, wlDataOfferConstructorMID, ptr_to_jlong(offer));

    if (wlListenerCheckException(env) || obj == NULL) {
        free(offer);
        return NULL;
    }

    // Cleared in DataOffer.destroy()
    jobject globalRef = (*env)->NewGlobalRef(env, obj);

    if (wlListenerCheckException(env) || globalRef == NULL) {
        (*env)->DeleteLocalRef(env, obj);
        free(offer);
        return NULL;
    }

    offer->javaObject = globalRef;
    offer->protocol = protocol;

    if (protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        struct wl_data_offer *wlDataOffer = waylandObject;
        offer->wlDataOffer = wlDataOffer;
        wl_data_offer_add_listener(wlDataOffer, &wl_data_offer_listener, offer);
    }

    if (protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION) {
        struct zwp_primary_selection_offer_v1 *zwpPrimarySelectionOffer = waylandObject;
        offer->zwpPrimarySelectionOffer = zwpPrimarySelectionOffer;
        zwp_primary_selection_offer_v1_add_listener(zwpPrimarySelectionOffer, &zwp_primary_selection_offer_listener, offer);
    }

    if (protocol == DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
        struct ext_data_control_offer_v1 *extDataControlOffer = waylandObject;
        offer->extDataControlOffer = extDataControlOffer;
        ext_data_control_offer_v1_add_listener(extDataControlOffer, &ext_data_control_offer_listener, offer);
    }

    return offer;
}

static void
DataOffer_receive(struct DataOffer *offer, const char *mime, int fd)
{
    if (offer->protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        wl_data_offer_receive(offer->wlDataOffer, mime, fd);
    } else if (offer->protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION) {
        zwp_primary_selection_offer_v1_receive(offer->zwpPrimarySelectionOffer, mime, fd);
    } else if (offer->protocol == DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
        ext_data_control_offer_v1_receive(offer->extDataControlOffer, mime, fd);
    }
}

static void
DataOffer_accept(struct DataOffer *offer, uint32_t serial, const char *mime)
{
    if (offer->protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        wl_data_offer_accept(offer->wlDataOffer, serial, mime);
    }
}

static void
DataOffer_finishDnD(struct DataOffer *offer)
{
    if (offer->protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        wl_data_offer_finish(offer->wlDataOffer);
    }
}

static void
DataOffer_setDnDActions(struct DataOffer *offer, int dnd_actions, int preferred_action)
{
    if (offer->protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        wl_data_offer_set_actions(offer->wlDataOffer, dnd_actions, preferred_action);
    }
}

static void
DataOffer_callOfferHandler(struct DataOffer *offer, const char *mime)
{
    assert(offer != NULL);

    if (offer->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    jstring mimeJavaString = wlUtf8ToJavaString(env, mime);
    if (wlListenerCheckException(env) || mimeJavaString == NULL) {
        return;
    }

    (*env)->CallVoidMethod(env, offer->javaObject, wlDataOfferHandleOfferMimeMID, mimeJavaString);
    wlListenerCheckException(env);
    (*env)->DeleteLocalRef(env, mimeJavaString);
}

static void
DataOffer_callSelectionHandler(struct DataDevice *dataDevice, struct DataOffer *offer,
                               enum DataTransferProtocol protocol,
                               enum ClipboardSelection selection)
{
    assert(dataDevice != NULL);
    // offer can be NULL, this means that the selection was cleared
    jobject offerObject = NULL;
    if (offer != NULL) {
        offerObject = offer->javaObject;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    (*env)->CallVoidMethod(env, dataDevice->javaObject, wlDataDeviceHandleSelectionMID, offerObject, protocol, selection);
    wlListenerCheckException(env);
}

static void
DataDevice_drainSourceDeletionQueue(struct DataDevice *dataDevice, JNIEnv* env) {
    pthread_mutex_lock(&dataDevice->sourceDelMutex);

    struct DataSource* source = dataDevice->sourceDelQueue;

    while (source != NULL) {
        if (source->protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
            wl_data_source_destroy(source->wlDataSource);
        } else if (source->protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION) {
            zwp_primary_selection_source_v1_destroy(source->zwpPrimarySelectionSource);
        } else if (source->protocol == DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
            ext_data_control_source_v1_destroy(source->extDataControlSource);
        }

        if (source->dragIconBuffer) {
            wl_buffer_destroy(source->dragIconBuffer);
        }

        if (source->dragIcon) {
            wl_surface_destroy(source->dragIcon);
        }

        if (source->javaObject != NULL) {
            (*env)->DeleteGlobalRef(env, source->javaObject);
        }

        struct DataSource* next = source->nextDel;
        free(source);
        source = next;
    }

    dataDevice->sourceDelQueue = NULL;

    pthread_mutex_unlock(&dataDevice->sourceDelMutex);
}

static void
DataDevice_drainOfferDeletionQueue(struct DataDevice *dataDevice, JNIEnv* env) {
    pthread_mutex_lock(&dataDevice->offerDelMutex);

    struct DataOffer* offer = dataDevice->offerDelQueue;

    while (offer != NULL) {
        if (offer->protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
            wl_data_offer_destroy(offer->wlDataOffer);
        } else if (offer->protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION) {
            zwp_primary_selection_offer_v1_destroy(offer->zwpPrimarySelectionOffer);
        } else if (offer->protocol == DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
            ext_data_control_offer_v1_destroy(offer->extDataControlOffer);
        }

        if (offer->javaObject != NULL) {
            (*env)->DeleteGlobalRef(env, offer->javaObject);
        }

        struct DataOffer* next = offer->nextDel;
        free(offer);
        offer = next;
    }

    dataDevice->offerDelQueue = NULL;

    pthread_mutex_unlock(&dataDevice->offerDelMutex);
}

// Event handlers

static void
wl_data_source_handle_target(void *user, struct wl_data_source *wl_data_source, const char *mime)
{
    struct DataSource *source = user;
    assert(source != NULL);

    if (source->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    jstring mimeJavaString = wlUtf8ToJavaString(env, mime);
    if (wlListenerCheckException(env) || mimeJavaString == NULL) {
        return;
    }

    (*env)->CallVoidMethod(env, source->javaObject, wlDataSourceHandleTargetAcceptsMimeMID, mimeJavaString);
    wlListenerCheckException(env);
    (*env)->DeleteLocalRef(env, mimeJavaString);
}

static void
wl_data_source_handle_send(void *user, struct wl_data_source *wl_data_source, const char *mime, int32_t fd)
{
    struct DataSource *source = user;
    DataSource_handleSend(source, mime, fd);
}

static void
wl_data_source_handle_cancelled(void *user, struct wl_data_source *wl_data_source)
{
    struct DataSource *source = user;
    DataSource_handleCancelled(source);
}

static void
wl_data_source_handle_dnd_drop_performed(void *user, struct wl_data_source *wl_data_source)
{
    struct DataSource *source = user;
    assert(source != NULL);

    if (source->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    (*env)->CallVoidMethod(env, source->javaObject, wlDataSourceHandleDnDDropPerformedMID);
    wlListenerCheckException(env);
}

static void
wl_data_source_handle_dnd_finished(void *user, struct wl_data_source *wl_data_source)
{
    struct DataSource *source = user;
    assert(source != NULL);

    if (source->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    (*env)->CallVoidMethod(env, source->javaObject, wlDataSourceHandleDnDFinishedMID);
    wlListenerCheckException(env);
}

static void
wl_data_source_handle_action(void *user, struct wl_data_source *wl_data_source, uint32_t action)
{
    struct DataSource *source = user;
    assert(source != NULL);

    if (source->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    (*env)->CallVoidMethod(env, source->javaObject, wlDataSourceHandleDnDActionMID, action);
    wlListenerCheckException(env);
}

static void
zwp_primary_selection_source_handle_send(
        void *user, struct zwp_primary_selection_source_v1 *zwp_primary_selection_source_v1, const char *mime,
        int32_t fd)
{
    struct DataSource *source = user;
    DataSource_handleSend(source, mime, fd);
}

static void
zwp_primary_selection_source_handle_cancelled(void *user,
                                              struct zwp_primary_selection_source_v1 *zwp_primary_selection_source_v1)
{
    struct DataSource *source = user;
    DataSource_handleCancelled(source);
}

static void
ext_data_control_source_handle_send(void *user,
                                    struct ext_data_control_source_v1 *ext_data_control_source,
                                    const char *mime,
                                    int32_t fd)
{
    struct DataSource *source = user;
    DataSource_handleSend(source, mime, fd);
}

static void
ext_data_control_source_handle_cancelled(void *user,
                                         struct ext_data_control_source_v1 *ext_data_control_source)
{
    struct DataSource *source = user;
    DataSource_handleCancelled(source);
}

static void
wl_data_offer_handle_offer(void *user, struct wl_data_offer *wl_data_offer, const char *mime)
{
    DataOffer_callOfferHandler((struct DataOffer *) user, mime);
}

static void
wl_data_offer_handle_source_actions(void *user, struct wl_data_offer *wl_data_offer, uint32_t source_actions)
{
    struct DataOffer *offer = user;
    assert(offer != NULL);

    if (offer->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    (*env)->CallVoidMethod(env, offer->javaObject, wlDataOfferHandleSourceActionsMID, (jint) source_actions);
    wlListenerCheckException(env);
}

static void
wl_data_offer_handle_action(void *user, struct wl_data_offer *wl_data_offer, uint32_t action)
{
    struct DataOffer *offer = user;
    assert(offer != NULL);

    if (offer->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    (*env)->CallVoidMethod(env, offer->javaObject, wlDataOfferHandleActionMID, (jint) action);
    wlListenerCheckException(env);
}

static void
zwp_primary_selection_offer_handle_offer(void *user,
                                         struct zwp_primary_selection_offer_v1 *zwp_primary_selection_offer_v1,
                                         const char *mime)
{
    DataOffer_callOfferHandler((struct DataOffer *) user, mime);
}

static void
ext_data_control_offer_handle_offer(void* user,
                                    struct ext_data_control_offer_v1 *offer,
                                    const char *mime)
{
    DataOffer_callOfferHandler((struct DataOffer *) user, mime);
}

static void
wl_data_device_handle_data_offer(void *user, struct wl_data_device *wl_data_device, struct wl_data_offer *id)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);

    struct DataOffer *offer = DataOffer_create(dataDevice, DATA_TRANSFER_PROTOCOL_WAYLAND, id);
    if (offer == NULL) {
        // This can only happen in OOM scenarios.
        // We can't throw a Java exception here.
        // Destroy the offer, since we won't be able to do anything useful with it.
        wl_data_offer_destroy(id);
        return;
    }
    // no memory leak here: allocated DataOffer object will be
    // associated with the wl_data_offer
}

static void
wl_data_device_handle_enter(void *user,
                            struct wl_data_device *wl_data_device,
                            uint32_t serial,
                            struct wl_surface *surface,
                            wl_fixed_t x,
                            wl_fixed_t y,
                            struct wl_data_offer *id)
{
    if (id == NULL) {
        // The offer can be NULL as per protocol spec, but there's nothing sensible to do in this case
        return;
    }

    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);
    struct DataOffer *offer = (struct DataOffer *) wl_data_offer_get_user_data(id);
    assert(offer != NULL);

    if (offer->javaObject == NULL) {
        return;
    }

    JNIEnv *env = getEnv();
    assert(env != NULL);

    (*env)->CallVoidMethod(env, dataDevice->javaObject, wlDataDeviceHandleDnDEnterMID, offer->javaObject,
                           (jlong) serial,
                           ptr_to_jlong(surface), wl_fixed_to_double(x), wl_fixed_to_double(y));
    wlListenerCheckException(env);
}

static void
wl_data_device_handle_leave(void *user, struct wl_data_device *wl_data_device)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);

    JNIEnv *env = getEnv();
    assert(env != NULL);
    (*env)->CallVoidMethod(env, dataDevice->javaObject, wlDataDeviceHandleDnDLeaveMID);
    wlListenerCheckException(env);
}

static void
wl_data_device_handle_motion(
        void *user, struct wl_data_device *wl_data_device, uint32_t time, wl_fixed_t x, wl_fixed_t y)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);

    JNIEnv *env = getEnv();
    assert(env != NULL);
    (*env)->CallVoidMethod(env, dataDevice->javaObject, wlDataDeviceHandleDnDMotionMID, (jlong) time,
                           wl_fixed_to_double(x),
                           wl_fixed_to_double(y));
    wlListenerCheckException(env);
}

static void
wl_data_device_handle_drop(void *user, struct wl_data_device *wl_data_device)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);

    JNIEnv *env = getEnv();
    assert(env != NULL);
    (*env)->CallVoidMethod(env, dataDevice->javaObject, wlDataDeviceHandleDnDDropMID);
    wlListenerCheckException(env);
}

static void
wl_data_device_handle_selection(void *user, struct wl_data_device *wl_data_device, struct wl_data_offer *id)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);
    struct DataOffer *offer = NULL;

    // id can be NULL, this means that the selection was cleared
    if (id != NULL) {
        offer = (struct DataOffer *) wl_data_offer_get_user_data(id);
        assert(offer != NULL);
    }

    DataOffer_callSelectionHandler(dataDevice, offer, DATA_TRANSFER_PROTOCOL_WAYLAND, CLIPBOARD_SELECTION_DEFAULT);
}

static void
zwp_primary_selection_device_handle_data_offer(void *user,
                                               struct zwp_primary_selection_device_v1 *zwp_primary_selection_device_v1,
                                               struct zwp_primary_selection_offer_v1 *id)
{
    struct DataDevice *dataDevice = user;
    struct DataOffer *offer = DataOffer_create(dataDevice, DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION, id);
    if (offer == NULL) {
        // This can only happen in OOM scenarios.
        // We can't throw a Java exception here.
        // Destroy the offer, since we won't be able to do anything useful with it.
        zwp_primary_selection_offer_v1_destroy(id);
        return;
    }
    // no memory leak here: allocated DataOffer object will be
    // associated with the zwp_primary_selection_offer_v1
}

static void
zwp_primary_selection_device_handle_selection(void *user,
                                              struct zwp_primary_selection_device_v1 *zwp_primary_selection_device_v1,
                                              struct zwp_primary_selection_offer_v1 *id)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);

    struct DataOffer *offer = NULL;

    // id can be NULL, this means that the selection was cleared
    if (id != NULL) {
        offer = (struct DataOffer *) zwp_primary_selection_offer_v1_get_user_data(id);
        assert(offer != NULL);
    }

    DataOffer_callSelectionHandler(dataDevice, offer, DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION, CLIPBOARD_SELECTION_PRIMARY);
}

static void
ext_data_control_device_handle_data_offer(void *user,
                                          struct ext_data_control_device_v1 *ext_data_control_device_v1,
                                          struct ext_data_control_offer_v1 *id)
{
    struct DataDevice *dataDevice = user;
    struct DataOffer *offer = DataOffer_create(dataDevice, DATA_TRANSFER_PROTOCOL_DATA_CONTROL, id);
    if (offer == NULL) {
        // This can only happen in OOM scenarios.
        // We can't throw a Java exception here.
        // Destroy the offer, since we won't be able to do anything useful with it.
        ext_data_control_offer_v1_destroy(id);
        return;
    }
    // no memory leak here: allocated DataOffer object will be
    // associated with the ext_data_control_offer_v1
}

static void
ext_data_control_device_handle_selection(void *user,
                                         struct ext_data_control_device_v1 *ext_data_control_device_v1,
                                         struct ext_data_control_offer_v1 *id)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);

    struct DataOffer *offer = NULL;

    // id can be NULL, this means that the selection was cleared
    if (id != NULL) {
        offer = (struct DataOffer *) ext_data_control_offer_v1_get_user_data(id);
        assert(offer != NULL);
    }

    DataOffer_callSelectionHandler(dataDevice, offer, DATA_TRANSFER_PROTOCOL_DATA_CONTROL, CLIPBOARD_SELECTION_DEFAULT);
}

static void
ext_data_control_device_handle_finished(void *user,
                                        struct ext_data_control_device_v1 *ext_data_control_device_v1)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);

    // clear selections
    DataOffer_callSelectionHandler(dataDevice, NULL, DATA_TRANSFER_PROTOCOL_DATA_CONTROL, CLIPBOARD_SELECTION_DEFAULT);
    DataOffer_callSelectionHandler(dataDevice, NULL, DATA_TRANSFER_PROTOCOL_DATA_CONTROL, CLIPBOARD_SELECTION_PRIMARY);

    ext_data_control_device_v1_destroy(ext_data_control_device_v1);
    dataDevice->extDataControlDevice = NULL;
}

static void
ext_data_control_device_handle_primary_selection(void *user,
                                                 struct ext_data_control_device_v1 *ext_data_control_device_v1,
                                                 struct ext_data_control_offer_v1 *id)
{
    struct DataDevice *dataDevice = user;
    assert(dataDevice != NULL);

    struct DataOffer *offer = NULL;

    // id can be NULL, this means that the selection was cleared
    if (id != NULL) {
        offer = (struct DataOffer *) ext_data_control_offer_v1_get_user_data(id);
        assert(offer != NULL);
    }

    DataOffer_callSelectionHandler(dataDevice, offer, DATA_TRANSFER_PROTOCOL_DATA_CONTROL, CLIPBOARD_SELECTION_PRIMARY);
}

// JNI functions

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataDevice_initIDs(JNIEnv *env, jclass clazz)
{
    if (!initJavaRefs(env)) {
        JNU_ThrowInternalError(env, "Failed to initialize WLDataDevice java refs");
    }
}

JNIEXPORT jlong JNICALL
Java_sun_awt_wl_WLDataDevice_initNative(JNIEnv *env, jobject obj, jlong wlSeatPtr)
{
    struct wl_seat *seat = (wlSeatPtr == 0) ? wl_seat : (struct wl_seat *) jlong_to_ptr(wlSeatPtr);

    struct DataDevice *dataDevice = calloc(1, sizeof(struct DataDevice));
    if (dataDevice == NULL) {
        JNU_ThrowOutOfMemoryError(env, "Failed to allocate DataDevice");
        return 0;
    }

    pthread_mutex_init(&dataDevice->sourceDelMutex, NULL);
    pthread_mutex_init(&dataDevice->offerDelMutex, NULL);

    dataDevice->javaObject = (*env)->NewGlobalRef(env, obj);
    if ((*env)->ExceptionCheck(env)) {
        goto error_cleanup;
    }
    if (dataDevice->javaObject == NULL) {
        JNU_ThrowInternalError(env, "Failed to initialize WLDataDevice");
        goto error_cleanup;
    }

    dataDevice->wlDataDevice = wl_data_device_manager_get_data_device(wl_ddm, seat);
    if (dataDevice->wlDataDevice == NULL) {
        JNU_ThrowInternalError(env, "Couldn't get a Wayland data device");
        goto error_cleanup;
    }

    dataDevice->zwpPrimarySelectionDevice = NULL;
    if (zwp_selection_dm != NULL) {
        dataDevice->zwpPrimarySelectionDevice = zwp_primary_selection_device_manager_v1_get_device(zwp_selection_dm,
                                                                                                   seat);
        if (dataDevice->zwpPrimarySelectionDevice == NULL) {
            JNU_ThrowInternalError(env, "Couldn't get zwp_primary_selection_device");
            goto error_cleanup;
        }
    }

    dataDevice->extDataControlDevice = NULL;
    if (ext_data_control_manager != NULL) {
        dataDevice->extDataControlDevice = ext_data_control_manager_v1_get_data_device(ext_data_control_manager, seat);
    }

    dataDevice->dataSourceQueue = wl_display_create_queue(wl_display);
    if (dataDevice->dataSourceQueue == NULL) {
        JNU_ThrowInternalError(env, "Couldn't create an event queue for the data device");
        goto error_cleanup;
    }

    wl_data_device_add_listener(dataDevice->wlDataDevice, &wl_data_device_listener, dataDevice);

    if (dataDevice->zwpPrimarySelectionDevice != NULL) {
        zwp_primary_selection_device_v1_add_listener(dataDevice->zwpPrimarySelectionDevice,
                                                     &zwp_primary_selection_device_listener,
                                                     dataDevice);
    }

    if (dataDevice->extDataControlDevice != NULL) {
        ext_data_control_device_v1_add_listener(dataDevice->extDataControlDevice,
                                                &ext_data_control_device_listener,
                                                dataDevice);
    }

    return ptr_to_jlong(dataDevice);

error_cleanup:
    pthread_mutex_destroy(&dataDevice->sourceDelMutex);
    pthread_mutex_destroy(&dataDevice->offerDelMutex);

    if (dataDevice->dataSourceQueue != NULL) {
        wl_event_queue_destroy(dataDevice->dataSourceQueue);
    }

    if (dataDevice->zwpPrimarySelectionDevice != NULL) {
        zwp_primary_selection_device_v1_destroy(dataDevice->zwpPrimarySelectionDevice);
    }

    if (dataDevice->wlDataDevice != NULL) {
        wl_data_device_destroy(dataDevice->wlDataDevice);
    }

    if (dataDevice->javaObject != NULL) {
        (*env)->DeleteGlobalRef(env, dataDevice->javaObject);
    }

    if (dataDevice != NULL) {
        free(dataDevice);
    }
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_sun_awt_wl_WLDataDevice_isProtocolSupportedImpl(JNIEnv *env, jclass clazz, jlong nativePtr, jint protocol)
{
    struct DataDevice *dataDevice = jlong_to_ptr(nativePtr);
    assert(dataDevice != NULL);

    if (protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        return true;
    }

    if (protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION) {
        return dataDevice->zwpPrimarySelectionDevice != NULL;
    }

    if (protocol == DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
        return dataDevice->extDataControlDevice != NULL;
    }

    return false;
}

JNIEXPORT jboolean JNICALL
Java_sun_awt_wl_WLDataDevice_dispatchDataSourceQueueOnceImpl(JNIEnv *env, jclass clazz, jlong nativePtr)
{
    struct DataDevice *dataDevice = jlong_to_ptr(nativePtr);
    assert(dataDevice != NULL);

    bool ok = wl_display_dispatch_queue(wl_display, dataDevice->dataSourceQueue) != -1;
    DataDevice_drainSourceDeletionQueue(dataDevice, env);
    wlRethrowPendingListenerException(env);
    return ok;
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataDevice_setSelectionImpl(JNIEnv *env,
                                              jclass clazz,
                                              jlong dataDeviceNativePtr,
                                              jint protocol,
                                              jint selectionType,
                                              jlong dataSourceNativePtr,
                                              jlong serial)
{
    struct DataDevice *dataDevice = jlong_to_ptr(dataDeviceNativePtr);
    assert(dataDevice != NULL);

    struct DataSource *source = jlong_to_ptr(dataSourceNativePtr);

    if (protocol == DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
        if (selectionType == CLIPBOARD_SELECTION_DEFAULT) {
            ext_data_control_device_v1_set_selection(dataDevice->extDataControlDevice, (source == NULL) ? NULL : source->extDataControlSource);
        } else if (selectionType == CLIPBOARD_SELECTION_PRIMARY) {
            ext_data_control_device_v1_set_primary_selection(dataDevice->extDataControlDevice, (source == NULL) ? NULL : source->extDataControlSource);
        }
    } else if (protocol == DATA_TRANSFER_PROTOCOL_WAYLAND && selectionType == CLIPBOARD_SELECTION_DEFAULT) {
        wl_data_device_set_selection(dataDevice->wlDataDevice, (source == NULL) ? NULL : source->wlDataSource, serial);
    } else if (protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION  && selectionType == CLIPBOARD_SELECTION_PRIMARY) {
        zwp_primary_selection_device_v1_set_selection(
                dataDevice->zwpPrimarySelectionDevice, (source == NULL) ? NULL : source->zwpPrimarySelectionSource,
                serial);
    }
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataDevice_startDragImpl(JNIEnv *env, jclass clazz, jlong dataDeviceNativePtr,
                                           jlong dataSourceNativePtr, jlong wlSurfacePtr,
                                           jlong serial)
{
    struct DataDevice *dataDevice = jlong_to_ptr(dataDeviceNativePtr);
    assert(dataDevice != NULL);

    struct DataSource *source = jlong_to_ptr(dataSourceNativePtr);
    assert(source != NULL);

    wl_data_device_start_drag(dataDevice->wlDataDevice, source->wlDataSource, jlong_to_ptr(wlSurfacePtr),
                              source->dragIcon, serial);
    if (source->dragIcon != NULL) {
        wl_surface_commit(source->dragIcon);
    }
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataDevice_performDeletionsOnEDTImpl(JNIEnv *env, jclass clazz, jlong dataDeviceNativePtr) {
    struct DataDevice *dataDevice = jlong_to_ptr(dataDeviceNativePtr);
    assert(dataDevice != NULL);
    DataDevice_drainOfferDeletionQueue(dataDevice, env);
}

JNIEXPORT jboolean JNICALL
Java_sun_awt_wl_WLDataDevice_waitUntilReadableImpl(JNIEnv *env, jclass clazz, jint fd, jint timeoutMs)
{
    struct pollfd pollfd = {0};
    pollfd.fd = fd;
    pollfd.events = POLLIN;

    struct timespec deadline = {0};
    bool hasDeadline = timeoutMs >= 0 && clock_gettime(CLOCK_MONOTONIC, &deadline) == 0;
    if (hasDeadline) {
        deadline.tv_sec += timeoutMs / 1000;
        deadline.tv_nsec += (timeoutMs % 1000) * 1000000L;
        if (deadline.tv_nsec >= 1000000000L) {
            deadline.tv_sec += 1;
            deadline.tv_nsec -= 1000000000L;
        }
    }

    int remainingMs = timeoutMs;
    while (1) {
        int ret = poll(&pollfd, 1, remainingMs);
        if (ret == -1) {
            if (errno == EINTR) {
                if (hasDeadline) {
                    struct timespec now = {0};
                    if (clock_gettime(CLOCK_MONOTONIC, &now) == 0) {
                        int64_t diffNs = ((int64_t) deadline.tv_sec - (int64_t) now.tv_sec) * 1000000000LL
                                         + ((int64_t) deadline.tv_nsec - (int64_t) now.tv_nsec);
                        if (diffNs <= 0) {
                            return JNI_FALSE;
                        }
                        int64_t diffMs = (diffNs + 999999LL) / 1000000LL;
                        remainingMs = (diffMs > INT_MAX) ? INT_MAX : (int) diffMs;
                    }
                }
                continue;
            }
            JNU_ThrowIOExceptionWithMessageAndLastError(env, "poll");
            return JNI_FALSE;
        }
        if (ret == 0) {
            return JNI_FALSE;
        }

        return !!(pollfd.revents & (POLLIN | POLLERR | POLLHUP | POLLNVAL));
    }
}

JNIEXPORT jlong JNICALL
Java_sun_awt_wl_WLDataSource_initNative(JNIEnv *env, jobject javaObject, jlong dataDeviceNativePtr, jint protocol)
{
    struct DataDevice *dataDevice = jlong_to_ptr(dataDeviceNativePtr);
    assert(dataDevice != NULL);

    struct DataSource *source = calloc(1, sizeof(struct DataSource));

    if (source == NULL) {
        JNU_ThrowOutOfMemoryError(env, "Failed to allocate DataSource");
        return 0;
    }

    source->dataDevice = dataDevice;

    // cleaned up in WLDataSource.destroy()
    source->javaObject = (*env)->NewGlobalRef(env, javaObject);
    if ((*env)->ExceptionCheck(env)) {
        free(source);
        return 0;
    }
    if (source->javaObject == NULL) {
        free(source);
        JNU_ThrowInternalError(env, "Failed to create a reference to WLDataSource");
        return 0;
    }

    if (protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION && !zwp_selection_dm) {
        protocol = DATA_TRANSFER_PROTOCOL_WAYLAND;
    }

    source->protocol = protocol;

    if (protocol == DATA_TRANSFER_PROTOCOL_WAYLAND) {
        // To avoid race conditions when setting the dispatch queue,
        // it's necessary to do this dance with wl_proxy_create_wrapper.
        // See the docs for wl_proxy_create_wrapper for more details

        struct wl_data_device_manager* dmWrapper = wl_proxy_create_wrapper(wl_ddm);
        struct wl_data_source *wlDataSource = NULL;

        if (dmWrapper != NULL) {
            wl_proxy_set_queue((struct wl_proxy *) dmWrapper, dataDevice->dataSourceQueue);
            wlDataSource = wl_data_device_manager_create_data_source(dmWrapper);
            wl_proxy_wrapper_destroy(dmWrapper);
        }

        if (wlDataSource == NULL) {
            free(source);
            JNU_ThrowByName(env, "java/awt/AWTError", "Wayland error creating wl_data_source proxy");
            return 0;
        }

        source->wlDataSource = wlDataSource;

        wl_data_source_add_listener(wlDataSource, &wl_data_source_listener, source);
    }

    if (protocol == DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION) {
        struct zwp_primary_selection_device_manager_v1 *dmWrapper = wl_proxy_create_wrapper(zwp_selection_dm);
        struct zwp_primary_selection_source_v1 *zwpPrimarySelectionSource = NULL;

        if (dmWrapper != NULL) {
            wl_proxy_set_queue((struct wl_proxy *) dmWrapper, dataDevice->dataSourceQueue);
            zwpPrimarySelectionSource = zwp_primary_selection_device_manager_v1_create_source(dmWrapper);
            wl_proxy_wrapper_destroy(dmWrapper);
        }

        if (zwpPrimarySelectionSource == NULL) {
            free(source);
            JNU_ThrowByName(env, "java/awt/AWTError", "Wayland error creating zwp_primary_selection_source_v1 proxy");
            return 0;
        }

        source->zwpPrimarySelectionSource = zwpPrimarySelectionSource;

        zwp_primary_selection_source_v1_add_listener(zwpPrimarySelectionSource,
                                                     &zwp_primary_selection_source_v1_listener, source);
    }

    if (protocol == DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
        struct ext_data_control_manager_v1 *dmWrapper = wl_proxy_create_wrapper(ext_data_control_manager);
        struct ext_data_control_source_v1 *extDataControlSource = NULL;

        if (dmWrapper != NULL) {
            wl_proxy_set_queue((struct wl_proxy *) dmWrapper, dataDevice->dataSourceQueue);
            extDataControlSource = ext_data_control_manager_v1_create_data_source(dmWrapper);
            wl_proxy_wrapper_destroy(dmWrapper);
        }

        if (extDataControlSource == NULL) {
            free(source);
            JNU_ThrowByName(env, "java/awt/AWTError", "Wayland error creating ext_data_control_source_v1 proxy");
            return 0;
        }

        source->extDataControlSource = extDataControlSource;
        ext_data_control_source_v1_add_listener(extDataControlSource, &ext_data_control_source_listener, source);
    }

    return ptr_to_jlong(source);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataSource_offerMimeImpl(JNIEnv *env,
                                           jclass clazz,
                                           jlong nativePtr,
                                           jstring mimeJavaString)
{
    struct DataSource *source = jlong_to_ptr(nativePtr);
    char *mime = wlJavaStringToUtf8(env, mimeJavaString);
    if ((*env)->ExceptionCheck(env) || mime == NULL) {
        return;
    }
    DataSource_offer(source, mime);
    free(mime);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataSource_destroyImpl(JNIEnv *env, jclass clazz, jlong nativePtr)
{
    struct DataSource *source = jlong_to_ptr(nativePtr);
    if (source == NULL) {
        return;
    }

    assert(source->dataDevice != NULL);
    struct DataDevice* dataDevice = source->dataDevice;

    pthread_mutex_lock(&dataDevice->sourceDelMutex);
    source->nextDel = dataDevice->sourceDelQueue;
    dataDevice->sourceDelQueue = source;
    pthread_mutex_unlock(&dataDevice->sourceDelMutex);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataSource_setDnDActionsImpl(JNIEnv *env,
                                               jclass clazz,
                                               jlong nativePtr,
                                               jint actions)
{
    struct DataSource *source = jlong_to_ptr(nativePtr);
    DataSource_setDnDActions(source, actions);
}

JNIEXPORT void JNICALL Java_sun_awt_wl_WLDataSource_setDnDIconImpl
  (JNIEnv * env, jclass clazz, jlong nativePtr, jint scale,
   jint width, jint height, jint offsetX, jint offsetY, jintArray pixels)
{
    struct DataSource *source = jlong_to_ptr(nativePtr);

    size_t pixelCount = (size_t)((*env)->GetArrayLength(env, pixels));
    size_t byteSize = pixelCount * 4U;
    if (byteSize >= INT32_MAX) {
        return;
    }

    jint *shmPixels = NULL;
    struct wl_shm_pool *pool = CreateShmPool(byteSize, "WLDataSource_DragIcon", (void**)&shmPixels, NULL);
    if (!pool) {
        return;
    }

    (*env)->GetIntArrayRegion(env, pixels, 0, pixelCount, shmPixels);
#if defined(__BYTE_ORDER__) && defined(__ORDER_BIG_ENDIAN__) && __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
    // Wayland requires little-endian data
    for (size_t i = 0; i < pixelCount; i++) {
        uint32_t value = (uint32_t)shmPixels[i];
        shmPixels[i] = (jint)((value & 0xFFU) << 24 |
                              (value & 0xFF00U) << 8 |
                              (value & 0xFF0000U) >> 8 |
                              (value & 0xFF000000U) >> 24 & 0xFFU);
    }
#endif

    source->dragIconBuffer = wl_shm_pool_create_buffer(pool, 0, width, height, width * 4, WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    if (!source->dragIconBuffer) {
        return;
    }

    source->dragIcon = wl_compositor_create_surface(wl_compositor);
    if (!source->dragIcon) {
        wl_buffer_destroy(source->dragIconBuffer);
        source->dragIconBuffer = NULL;
        return;
    }

#if WL_SURFACE_OFFSET_SINCE_VERSION >= 5
    int wl_compositor_version = wl_compositor_get_version(wl_compositor);
    if (wl_compositor_version >= 5) {
        wl_surface_attach(source->dragIcon, source->dragIconBuffer, 0, 0);
        wl_surface_offset(source->dragIcon, offsetX, offsetY);
    } else {
        wl_surface_attach(source->dragIcon, source->dragIconBuffer, offsetX, offsetY);
    }
#else
    wl_surface_attach(source->dragIcon, source->dragIconBuffer, offsetX, offsetY);
#endif

    if (scale >= 1) {
        wl_surface_set_buffer_scale(source->dragIcon, scale);
    }

    wl_surface_damage_buffer(source->dragIcon, 0, 0, width, height);

    // NOTE: we still need to commit the surface, this is done immediately after start_drag
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataOffer_destroyImpl(JNIEnv *env, jclass clazz, jlong nativePtr)
{
    assert(env != NULL);
    struct DataOffer *offer = jlong_to_ptr(nativePtr);

    if (offer == NULL) {
        return;
    }

    assert(offer->dataDevice != NULL);
    struct DataDevice* dataDevice = offer->dataDevice;

    pthread_mutex_lock(&dataDevice->offerDelMutex);
    offer->nextDel = dataDevice->offerDelQueue;
    dataDevice->offerDelQueue = offer;
    pthread_mutex_unlock(&dataDevice->offerDelMutex);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataOffer_acceptImpl(
        JNIEnv *env, jclass clazz, jlong nativePtr, jlong serial, jstring mimeJavaString)
{
    struct DataOffer *offer = jlong_to_ptr(nativePtr);
    char *mime = wlJavaStringToUtf8(env, mimeJavaString);
    if ((*env)->ExceptionCheck(env)) {
        return;
    }

    DataOffer_accept(offer, (uint32_t) serial, mime);
    free(mime);
}

JNIEXPORT jint JNICALL
Java_sun_awt_wl_WLDataOffer_openReceivePipe(JNIEnv *env,
                                            jclass clazz,
                                            jlong nativePtr,
                                            jstring mimeJavaString)
{
    struct DataOffer *offer = jlong_to_ptr(nativePtr);
    char *mime = wlJavaStringToUtf8(env, mimeJavaString);
    if ((*env)->ExceptionCheck(env) || mime == NULL) {
        return -1;
    }

    int fds[2];
    if (pipe2(fds, O_CLOEXEC) != 0) {
        JNU_ThrowIOExceptionWithMessageAndLastError(env, "pipe2");
        free(mime);
        return -1;
    }

    DataOffer_receive(offer, mime, fds[1]);
    free(mime);

    // Flush the request to receive
    wlFlushToServer(env);

    close(fds[1]);

    return fds[0];
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataOffer_finishDnDImpl(JNIEnv *env, jclass clazz, jlong nativePtr)
{
    struct DataOffer *offer = jlong_to_ptr(nativePtr);
    DataOffer_finishDnD(offer);
}

JNIEXPORT void JNICALL
Java_sun_awt_wl_WLDataOffer_setDnDActionsImpl(
        JNIEnv *env, jclass clazz, jlong nativePtr, jint actions, jint preferredAction)
{
    struct DataOffer *offer = jlong_to_ptr(nativePtr);
    DataOffer_setDnDActions(offer, actions, preferredAction);
}
