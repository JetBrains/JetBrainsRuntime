/*
 * Copyright 2026 JetBrains s.r.o.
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
 */

/*
 * A fake Vulkan ICD for VKProbeUnloadTest (JBR-10877). It behaves like the WSL D3D12 runtime
 * (libd3d12core.so, microsoft/wslg#1533): when loaded it registers a pthread TSD key with a destructor
 * and sets a value for the loading thread, and it never deletes the key. It reports no physical devices,
 * so the JBR Vulkan probe fails. If the probe then lets the loader unload this library, the loading
 * thread crashes when it exits, because glibc calls the destructor at an address that is no longer mapped.
 * Self-contained: no Vulkan headers needed.
 */
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef int32_t VkResult;
typedef void (*PFN_vkVoidFunction)(void);
#define VK_SUCCESS 0
#define ICD_LOADER_MAGIC 0x01CDC0DE

static pthread_key_t key;

static void tsd_destructor(void* value) {
    fprintf(stderr, "FakeVkIcdTsd: TSD destructor ran (library still mapped)\n");
}

__attribute__((constructor)) static void on_load(void) {
    pthread_key_create(&key, tsd_destructor);      /* never deleted, like libd3d12core.so */
    pthread_setspecific(key, (void*) 1);
    fprintf(stderr, "FakeVkIcdTsd: loaded\n");
}

typedef struct { uintptr_t loaderMagic; } DispatchableObject;

static VkResult fake_vkCreateInstance(const void* createInfo, const void* allocator, void** instance) {
    DispatchableObject* obj = calloc(1, 64);
    obj->loaderMagic = ICD_LOADER_MAGIC;
    *instance = obj;
    return VK_SUCCESS;
}

static void fake_vkDestroyInstance(void* instance, const void* allocator) {
    free(instance);
}

static VkResult fake_vkEnumeratePhysicalDevices(void* instance, uint32_t* count, void** devices) {
    *count = 0;                                    /* no device: the probe fails */
    return VK_SUCCESS;
}

static VkResult fake_vkEnumerateInstanceExtensionProperties(const char* layer, uint32_t* count, void* props) {
    *count = 0;
    return VK_SUCCESS;
}

static VkResult fake_vkEnumerateInstanceVersion(uint32_t* version) {
    *version = (1u << 22) | (3u << 12);            /* 1.3 */
    return VK_SUCCESS;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction vk_icdGetInstanceProcAddr(void* instance, const char* name) {
    if (strcmp(name, "vkCreateInstance") == 0) return (PFN_vkVoidFunction) fake_vkCreateInstance;
    if (strcmp(name, "vkDestroyInstance") == 0) return (PFN_vkVoidFunction) fake_vkDestroyInstance;
    if (strcmp(name, "vkEnumeratePhysicalDevices") == 0) return (PFN_vkVoidFunction) fake_vkEnumeratePhysicalDevices;
    if (strcmp(name, "vkEnumerateInstanceExtensionProperties") == 0)
        return (PFN_vkVoidFunction) fake_vkEnumerateInstanceExtensionProperties;
    if (strcmp(name, "vkEnumerateInstanceVersion") == 0) return (PFN_vkVoidFunction) fake_vkEnumerateInstanceVersion;
    if (strcmp(name, "vk_icdGetInstanceProcAddr") == 0) return (PFN_vkVoidFunction) vk_icdGetInstanceProcAddr;
    return NULL;
}

__attribute__((visibility("default")))
VkResult vk_icdNegotiateLoaderICDInterfaceVersion(uint32_t* version) {
    if (*version > 5) *version = 5;
    return VK_SUCCESS;
}
