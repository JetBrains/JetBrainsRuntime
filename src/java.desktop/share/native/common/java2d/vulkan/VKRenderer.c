/*
 * Copyright (c) 2024, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2024, JetBrains s.r.o.. All rights reserved.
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
#include <math.h>
#include <string.h>
#include "sun_java2d_vulkan_VKGPU.h"
#include "fontscalerdefs.h"
#include "VKUtil.h"
#include "VKAllocator.h"
#include "VKBuffer.h"
#include "VKBlitLoops.h"
#include "VKDevice.h"
#include "VKImage.h"
#include "VKRenderer.h"
#include "VKRenderQueue.h"
#include "VKSurfaceData.h"

/**
 * Pool of resources with associated timestamps, guarding their reuse.
 * The pool must only be manipulated via POOL_* macros.
 */
#define POOL(TYPE, NAME)                \
RING_BUFFER(struct PoolEntry_ ## NAME { \
    uint64_t timestamp;                 \
    TYPE value;                         \
}) NAME

/**
 * Take an available item from the pool. VAR is left unchanged if there is no available item.
 */
#define POOL_TAKE(RENDERER, NAME, VAR) do {                                                          \
    if (VKRenderer_CheckPoolEntryAvailable((RENDERER), RING_BUFFER_FRONT((RENDERER)->NAME))) {       \
        (VAR) = RING_BUFFER_FRONT((RENDERER)->NAME)->value; RING_BUFFER_POP_FRONT((RENDERER)->NAME); \
    }} while(0)

/**
 * Return an item to the pool. It will only become available again
 * after the next submitted batch of work completes execution on GPU.
 */
// In debug mode resource reuse will be randomly delayed by 3 timestamps in ~20% cases.
#define POOL_RETURN(RENDERER, NAME, VAR) (RING_BUFFER_PUSH_BACK((RENDERER)->NAME) = \
    (struct PoolEntry_ ## NAME) { .timestamp = (RENDERER)->writeTimestamp + (VK_DEBUG_RANDOM(20)*3), .value = (VAR) })

/**
 * Insert an item into the pool. It is available for POOL_TAKE immediately.
 * This is usually used for bulk insertion of newly created resources.
 */
#define POOL_INSERT(RENDERER, NAME, VAR) (RING_BUFFER_PUSH_FRONT((RENDERER)->NAME) = \
    (struct PoolEntry_ ## NAME) { .timestamp = 0ULL, .value = (VAR) })

/**
 * Destroy all remaining entries in a pool and free its memory.
 * Intended usage:
 *  POOL_DRAIN_FOR(renderer, poolName, entry) {
 *      destroyEntry(entry->value);
 *  }
 */
#define POOL_DRAIN_FOR(RENDERER, NAME, ENTRY) for (struct PoolEntry_ ## NAME *(ENTRY); VKRenderer_CheckPoolDrain( \
    &(RENDERER)->NAME, (ENTRY) = RING_BUFFER_FRONT((RENDERER)->NAME)); RING_BUFFER_POP_FRONT((RENDERER)->NAME))

/**
 * Free pool memory. It doesn't destroy remaining items.
 */
#define POOL_FREE(RENDERER, NAME) RING_BUFFER_FREE((RENDERER)->NAME)

typedef struct {
    VKCleanupHandler handler;
    void* data;
} VKCleanupEntry;

typedef struct {
    VKSwapchain *swapchain;
    VkFence fence;
    uint32_t imageIndex;
} VKPresentedImage;

/**
 * Renderer attached to the device.
 */
struct VKRenderer {
    VKDevice*          device;
    VKPipelineContext* pipelineContext;
    VKTexturePool*     texturePool;

    POOL(VkCommandBuffer,   commandBufferPool);
    POOL(VkCommandBuffer,   secondaryCommandBufferPool);
    POOL(VkSemaphore,       semaphorePool);
    POOL(VKBuffer,          vertexBufferPool);
    POOL(VKTexelBuffer,     maskFillBufferPool);
    POOL(VKCleanupEntry,    cleanupQueue);
    POOL(VkFence,           fencePool);
    ARRAY(VKMemory)         bufferMemoryPages;
    ARRAY(VkDescriptorPool) descriptorPools;
    ARRAY(VkDescriptorPool) imageDescriptorPools;

    /**
     * Last known timestamp reached by GPU execution. Resources with equal or less timestamp may be safely reused.
     */
    uint64_t readTimestamp;
    /**
     * Next timestamp to be recorded. This is the last checkpoint to be hit by GPU execution.
     */
    uint64_t writeTimestamp;

    VkSemaphore     timelineSemaphore;
    VkCommandPool   commandPool;
    VkCommandBuffer commandBuffer;

    struct Wait {
        ARRAY(VkSemaphore)          semaphores;
        ARRAY(VkPipelineStageFlags) stages;
    } wait;

    struct PendingPresentation {
        ARRAY(VkSwapchainKHR) swapchainHandles;
        ARRAY(VKSwapchain*)   swapchains;
        ARRAY(uint32_t)       indices;
        ARRAY(VkResult)       results;
        ARRAY(VkFence)        fences;
    } pendingPresentation;

    ARRAY(VKPresentedImage) presentedImages;
};

typedef struct {
    // Only sequential writes and no reads from mapped memory!
    void* data;
    VkDeviceSize offset;
    // Whether corresponding buffer was bound to command buffer.
    VkBool32 bound;
} BufferWritingState;

typedef struct {
    BufferWritingState state;
    uint32_t             elements;
} BufferWriting;

/**
 * Rendering-related info attached to the surface.
 */
struct VKRenderPass {
    VKRenderPassContext*       context;
    ARRAY(VkMappedMemoryRange) flushRanges;
    ARRAY(VKBuffer)            vertexBuffers;
    ARRAY(VKTexelBuffer)       maskFillBuffers;
    ARRAY(VKCleanupEntry)      cleanupQueue;
    ARRAY(VKSDOps*)            usedSurfaces;
    VkRenderPass               renderPass; // Non-owning.
    VkFramebuffer              framebuffer;
    VkCommandBuffer            commandBuffer;

    uint32_t           firstVertex;
    uint32_t           vertexCount;
    uint32_t           verticesPerInstance;
    BufferWritingState vertexBufferWriting;
    BufferWritingState maskFillBufferWriting;

    VKPipelineInfo       pipelineInfo;
    VKPipelineDescriptor state;
    uint64_t             constantsModCount; // Just a tag to detect when constants were changed.
    uint64_t             transformModCount; // Just a tag to detect when transform was changed.
    uint64_t             clipModCount; // Just a tag to detect when clip was changed.
    uint64_t             textureSourceModCount; // Just a tag to detect when the texture source was changed.
    VkBool32             pendingFlush    : 1;
    VkBool32             pendingCommands : 1;
    VkBool32             pendingClear    : 1;
};

// Rendering context is only accessed from VKRenderQueue_flushBuffer,
// which is only called from queue flusher thread, no need for synchronization.
static VKRenderingContext context = {
        .surface = NULL,
        .composite = ALPHA_COMPOSITE_SRC_OVER,
        .inAlphaType = ALPHA_TYPE_UNKNOWN,
        .shader = NO_SHADER,
        .shaderVariant = NO_SHADER_VARIANT,
        .vertexData = 0,
        .constantsModCount = 1,
        .transformModCount = 1,
        .constants = {
            .transform = J2D_VK_ID_TRANSFORM_INITIALIZER,
            .composite = { 0, 1.0f }
        },
        .textureSourceModCount = 1,
        .textureSource = {0},
        .clipModCount = 1,
        .clipRect = J2D_VK_NO_CLIP_RECT_INITIALIZER,
        .clipSpanVertices = { .as_untyped = {0} }
};

/**
 * Accessor to the global rendering context.
 */
VKRenderingContext *VKRenderer_GetContext() {
    return &context;
}

VKTexturePool *VKRenderer_GetTexturePool(VKRenderer* renderer) {
    return renderer->texturePool;
}
/**
 * Helper function for POOL_TAKE macro.
 */
static VkBool32 VKRenderer_CheckPoolEntryAvailable(VKRenderer* renderer, void* entry) {
    if (entry == NULL) return VK_FALSE;
    uint64_t timestamp = *((uint64_t*) entry);
    return renderer->readTimestamp >= timestamp ||
           (renderer->device->vkGetSemaphoreCounterValue(renderer->device->handle, renderer->timelineSemaphore,
                                                         &renderer->readTimestamp) == VK_SUCCESS &&
                                                         renderer->readTimestamp >= timestamp);
}

/**
 * Helper function for POOL_DRAIN_FOR macro.
 */
static VkBool32 VKRenderer_CheckPoolDrain(void* pool, void* entry) {
    if (entry != NULL) return VK_TRUE;
    if (pool != NULL) {
        // A small hack that should be fine, since we won't be using the element size in the deallocation
        RING_BUFFER(char) ring_buffer_as_char = { .as_untyped = *(untyped_ring_buffer_t*)pool };
        RING_BUFFER_FREE(ring_buffer_as_char);
    }
    return VK_FALSE;
}

#define VERTEX_BUFFER_SIZE (128 * 1024) // 128KiB - enough to draw 1820 quads (6 verts) with VKVertex.
#define VERTEX_BUFFER_PAGE_SIZE (1 * 1024 * 1024) // 1MiB - fits 8 buffers.
static void VKRenderer_FindVertexBufferMemoryType(VKMemoryRequirements* requirements) {
    VKAllocator_FindMemoryType(requirements, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_CACHED_BIT,
                               VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    VKAllocator_FindMemoryType(requirements, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, VK_ALL_MEMORY_PROPERTIES);
}
static VKBuffer VKRenderer_GetVertexBuffer(VKRenderer* renderer) {
    VKBuffer buffer = { .handle = VK_NULL_HANDLE };
    POOL_TAKE(renderer, vertexBufferPool, buffer);
    if (buffer.handle != VK_NULL_HANDLE) return buffer;
    uint32_t bufferCount = VERTEX_BUFFER_PAGE_SIZE / VERTEX_BUFFER_SIZE;
    DECL_ARRAY(VKBuffer, buffers,bufferCount);
    VKMemory page = VKBuffer_CreateBuffers(renderer->device, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                                           VKRenderer_FindVertexBufferMemoryType,
                                           VERTEX_BUFFER_SIZE, VERTEX_BUFFER_PAGE_SIZE, &bufferCount, buffers);
    VK_RUNTIME_ASSERT(page);
    ARRAY_PUSH_BACK(renderer->bufferMemoryPages) = page;
    for (uint32_t i = 1; i < bufferCount; i++) POOL_INSERT(renderer, vertexBufferPool, buffers[i]);
    return buffers[0];
}

#define MASK_FILL_BUFFER_SIZE (256 * 1024) // 256KiB = 256 typical MASK_FILL tiles
#define MASK_FILL_BUFFER_PAGE_SIZE (4 * 1024 * 1024) // 4MiB - fits 16 buffers
static void VKRenderer_FindMaskFillBufferMemoryType(VKMemoryRequirements* requirements) {
    VKAllocator_FindMemoryType(requirements, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                               VK_ALL_MEMORY_PROPERTIES);
    VKAllocator_FindMemoryType(requirements, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, VK_ALL_MEMORY_PROPERTIES);
}
static VKTexelBuffer VKRenderer_GetMaskFillBuffer(VKRenderer* renderer) {
    VKTexelBuffer buffer = { .buffer.handle = VK_NULL_HANDLE };
    POOL_TAKE(renderer, maskFillBufferPool, buffer);
    if (buffer.buffer.handle != VK_NULL_HANDLE) return buffer;
    uint32_t bufferCount = MASK_FILL_BUFFER_PAGE_SIZE / MASK_FILL_BUFFER_SIZE;
    DECL_ARRAY(VKBuffer, buffers, bufferCount);
    VKMemory page = VKBuffer_CreateBuffers(renderer->device, VK_BUFFER_USAGE_STORAGE_TEXEL_BUFFER_BIT,
                                           VKRenderer_FindMaskFillBufferMemoryType,
                                           MASK_FILL_BUFFER_SIZE, MASK_FILL_BUFFER_PAGE_SIZE, &bufferCount, buffers);
    VK_RUNTIME_ASSERT(page);
    DECL_ARRAY(VKTexelBuffer, texelBuffers, bufferCount);
    VkDescriptorPool descriptorPool = VKBuffer_CreateTexelBuffers(
            renderer->device, VK_FORMAT_R8_UNORM, VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER,
            renderer->pipelineContext->maskFillDescriptorSetLayout, bufferCount, buffers, texelBuffers);
    VK_RUNTIME_ASSERT(descriptorPool);
    for (uint32_t i = 1; i < bufferCount; i++) POOL_INSERT(renderer, maskFillBufferPool, texelBuffers[i]);
    ARRAY_PUSH_BACK(renderer->bufferMemoryPages) = page;
    ARRAY_PUSH_BACK(renderer->descriptorPools) = descriptorPool;
    return texelBuffers[0];
}

#define IMAGE_DESCRIPTOR_POOL_SIZE 64
static VkDescriptorSet VKRenderer_AllocateImageDescriptorSet(VKRenderer* renderer, VkDescriptorPool descriptorPool) {
    VKDevice* device = renderer->device;
    VkDescriptorSetAllocateInfo allocateInfo = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = descriptorPool,
        .descriptorSetCount = 1,
        .pSetLayouts = &renderer->pipelineContext->textureDescriptorSetLayout
    };
    VkDescriptorSet set;
    VkResult result = device->vkAllocateDescriptorSets(device->handle, &allocateInfo, &set);
    if (result == VK_SUCCESS) return set;
    if (result != VK_ERROR_OUT_OF_POOL_MEMORY && result != VK_ERROR_FRAGMENTED_POOL) {
        VK_IF_ERROR(result) VK_UNHANDLED_ERROR();
    }
    return VK_NULL_HANDLE;
}
void VKRenderer_CreateImageDescriptorSet(VKRenderer* renderer, VkDescriptorPool* descriptorPool, VkDescriptorSet* set) {
    VKDevice* device = renderer->device;
    for (ptrdiff_t i = (ptrdiff_t)renderer->imageDescriptorPools.size - 1; i >= 0; i--) {
        *set = VKRenderer_AllocateImageDescriptorSet(renderer, renderer->imageDescriptorPools.data[i]);
        if (*set != VK_NULL_HANDLE) {
            *descriptorPool = renderer->imageDescriptorPools.data[i];
            return;
        }
    }
    VkDescriptorPoolSize poolSize = {
        .type = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
        .descriptorCount = IMAGE_DESCRIPTOR_POOL_SIZE
    };
    VkDescriptorPoolCreateInfo poolInfo = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .flags = VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT,
        .poolSizeCount = 1,
        .pPoolSizes = &poolSize,
        .maxSets = IMAGE_DESCRIPTOR_POOL_SIZE
    };
    VK_IF_ERROR(device->vkCreateDescriptorPool(device->handle, &poolInfo, NULL, descriptorPool)) VK_UNHANDLED_ERROR();
    ARRAY_PUSH_BACK(renderer->imageDescriptorPools) = *descriptorPool;
    *set = VKRenderer_AllocateImageDescriptorSet(renderer, *descriptorPool);
}

void VKRenderer_CleanupPresentations(VKRenderer* renderer, VkBool32 wait, VKSwapchain *waitSwapchain) {
    // This is a remove_if loop, we remove entries from presentedImages, for which the fence was signaled.
    uint32_t outIndex = 0;
    for (uint32_t i = 0; i < renderer->presentedImages.size; ++i) {
        VKPresentedImage presentedImage = renderer->presentedImages.data[i];
        if (presentedImage.fence == VK_NULL_HANDLE) {
            // Shouldn't happen
            VKSwapchain_Release(presentedImage.swapchain);
            continue;
        }
        if (wait && (waitSwapchain == NULL || waitSwapchain == presentedImage.swapchain)) {
            renderer->device->vkWaitForFences(renderer->device->handle, 1, &presentedImage.fence, VK_TRUE, UINT64_MAX);
        }
        VkResult fenceStatus = renderer->device->vkGetFenceStatus(renderer->device->handle, presentedImage.fence);
        if (fenceStatus == VK_NOT_READY) {
            // not yet signaled, retain this entry
            renderer->presentedImages.data[outIndex++] = presentedImage;
            continue;
        }

        J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_CleanupPresentations: cleaning up swapchain %p, fence %p", presentedImage.swapchain, presentedImage.fence);
        VKSwapchain_Release(presentedImage.swapchain);
        renderer->device->vkResetFences(renderer->device->handle, 1, &presentedImage.fence);
        POOL_INSERT(renderer, fencePool, presentedImage.fence);
    }

    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_CleanupPresentations: cleaned up %u presentations out of %u",
        (uint32_t)(renderer->presentedImages.size - outIndex),
        (uint32_t)(renderer->presentedImages.size));

    ARRAY_RESIZE(renderer->presentedImages, outIndex);
}

static void VKRenderer_CleanupPendingResources(VKRenderer* renderer) {
    VKDevice* device = renderer->device;
    for (;;) {
        VKCleanupEntry entry = { NULL, NULL };
        POOL_TAKE(renderer, cleanupQueue, entry);
        if (entry.handler == NULL) break;
        entry.handler(device, entry.data);
    }
    VKRenderer_CleanupPresentations(renderer, VK_FALSE, NULL);
}

static VkSemaphore VKRenderer_AddPendingSemaphore(VKRenderer* renderer) {
    VKDevice* device = renderer->device;
    VkSemaphore semaphore = VK_NULL_HANDLE;
    POOL_TAKE(renderer, semaphorePool, semaphore);
    if (semaphore == VK_NULL_HANDLE) {
        VkSemaphoreCreateInfo createInfo = {
                .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO,
                .flags = 0
        };
        VK_IF_ERROR(device->vkCreateSemaphore(device->handle, &createInfo, NULL, &semaphore)) return VK_NULL_HANDLE;
    }
    POOL_RETURN(renderer, semaphorePool, semaphore);
    return semaphore;
}

/**
 * Wait till the GPU execution reached a given timestamp.
 */
static void VKRenderer_Wait(VKRenderer* renderer, uint64_t timestamp) {
    if (renderer->readTimestamp < timestamp) {
        VkSemaphoreWaitInfo semaphoreWaitInfo = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO,
            .flags = 0,
            .semaphoreCount = 1,
            .pSemaphores = &renderer->timelineSemaphore,
            .pValues = &timestamp
        };
        VK_IF_ERROR(renderer->device->vkWaitSemaphores(renderer->device->handle, &semaphoreWaitInfo, -1)) VK_UNHANDLED_ERROR();
        else renderer->readTimestamp = timestamp; // On success, update the last known timestamp.
    }
    VKRenderer_CleanupPendingResources(renderer);
}

void VKRenderer_Sync(VKRenderer* renderer) {
    if (renderer == NULL) return;
    // Wait for latest checkpoint to be hit by GPU.
    // This only affects commands performed by this renderer, unlike vkDeviceWaitIdle.
    VKRenderer_Wait(renderer, renderer->writeTimestamp - 1);
    VKRenderer_CleanupPresentations(renderer, VK_TRUE, NULL);
}

VKRenderer* VKRenderer_Create(VKDevice* device) {
    VKRenderer* renderer = calloc(1, sizeof(VKRenderer));
    VK_RUNTIME_ASSERT(renderer);

    renderer->pipelineContext = VKPipelines_CreateContext(device);
    if (renderer->pipelineContext == NULL) {
        VKRenderer_Destroy(renderer);
        return NULL;
    }

    renderer->texturePool = VKTexturePool_InitWithDevice(device);
    if (!renderer->texturePool) {
        VKRenderer_Destroy(renderer);
        return NULL;
    }

    // Create command pool
    // TODO we currently have single command pool with VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT
    //      we may need to consider having multiple pools to avoid resetting buffers one-by-one
    VkCommandPoolCreateInfo poolInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
            .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
            .queueFamilyIndex = device->queueFamily
    };
    VK_IF_ERROR(device->vkCreateCommandPool(device->handle, &poolInfo, NULL, &renderer->commandPool)) {
        VKRenderer_Destroy(renderer);
        return NULL;
    }

    // Create timeline semaphore
    VkSemaphoreTypeCreateInfo semaphoreTypeCreateInfo = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO,
            .semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE,
            .initialValue = 0
    };
    VkSemaphoreCreateInfo semaphoreCreateInfo = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO,
            .pNext = &semaphoreTypeCreateInfo,
            .flags = 0
    };
    VK_IF_ERROR(device->vkCreateSemaphore(device->handle, &semaphoreCreateInfo, NULL, &renderer->timelineSemaphore)) {
        VKRenderer_Destroy(renderer);
        return NULL;
    }

    renderer->readTimestamp = 0;
    renderer->writeTimestamp = 1;
    renderer->device = device;

    J2dRlsTraceLn(J2D_TRACE_INFO, "VKRenderer_Create: renderer=%p", renderer);
    return renderer;
}

void VKRenderer_Destroy(VKRenderer* renderer) {
    if (renderer == NULL) return;
    VKDevice* device = renderer->device;
    assert(device != NULL && device->allocator != NULL);
    VKRenderer_Sync(renderer);
    // TODO Ensure all surface render passes are released, so that no resources got stuck there.
    //      We can just form a linked list from all render passes to have access to them from the renderer.
    VKPipelines_DestroyContext(renderer->pipelineContext);

    // No need to destroy command buffers one by one, we will destroy the pool anyway.
    POOL_FREE(renderer, commandBufferPool);
    POOL_FREE(renderer, secondaryCommandBufferPool);
    POOL_DRAIN_FOR(renderer, semaphorePool, entry) {
        device->vkDestroySemaphore(device->handle, entry->value, NULL);
    }

    // Destroy buffer pools.
    POOL_DRAIN_FOR(renderer, vertexBufferPool, entry) {
        device->vkDestroyBuffer(device->handle, entry->value.handle, NULL);
    }
    POOL_DRAIN_FOR(renderer, maskFillBufferPool, entry) {
        // No need to destroy descriptor sets one by one, we will destroy the pool anyway.
        device->vkDestroyBufferView(device->handle, entry->value.view, NULL);
        device->vkDestroyBuffer(device->handle, entry->value.buffer.handle, NULL);
    }
    for (uint32_t i = 0; i < renderer->bufferMemoryPages.size; i++) {
        VKAllocator_Free(device->allocator, renderer->bufferMemoryPages.data[i]);
    }
    ARRAY_FREE(renderer->bufferMemoryPages);
    for (uint32_t i = 0; i < renderer->descriptorPools.size; i++) {
        device->vkDestroyDescriptorPool(device->handle, renderer->descriptorPools.data[i], NULL);
    }
    ARRAY_FREE(renderer->descriptorPools);

    VKTexturePool_Dispose(renderer->texturePool);

    for (uint32_t i = 0; i < renderer->imageDescriptorPools.size; i++) {
        device->vkDestroyDescriptorPool(device->handle, renderer->imageDescriptorPools.data[i], NULL);
    }
    ARRAY_FREE(renderer->imageDescriptorPools);

    device->vkDestroySemaphore(device->handle, renderer->timelineSemaphore, NULL);
    device->vkDestroyCommandPool(device->handle, renderer->commandPool, NULL);
    ARRAY_FREE(renderer->wait.semaphores);
    ARRAY_FREE(renderer->wait.stages);
    ARRAY_FREE(renderer->pendingPresentation.swapchainHandles);
    ARRAY_FREE(renderer->pendingPresentation.swapchains);
    ARRAY_FREE(renderer->pendingPresentation.indices);
    ARRAY_FREE(renderer->pendingPresentation.results);
    ARRAY_FREE(renderer->presentedImages);
    J2dRlsTraceLn(J2D_TRACE_INFO, "VKRenderer_Destroy(%p)", renderer);
    free(renderer);
}

/**
 * Record commands into primary command buffer (outside of a render pass).
 * Recorded commands will be sent for execution via VKRenderer_Flush.
 */
VkCommandBuffer VKRenderer_Record(VKRenderer* renderer) {
    if (renderer->commandBuffer != VK_NULL_HANDLE) {
        return renderer->commandBuffer;
    }
    VKDevice* device = renderer->device;
    VkCommandBuffer commandBuffer = VK_NULL_HANDLE;
    POOL_TAKE(renderer, commandBufferPool, commandBuffer);
    if (commandBuffer == VK_NULL_HANDLE) {
        VkCommandBufferAllocateInfo allocInfo = {
                .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                .commandPool = renderer->commandPool,
                .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
                .commandBufferCount = 1
        };
        VK_IF_ERROR(renderer->device->vkAllocateCommandBuffers(renderer->device->handle, &allocInfo, &commandBuffer)) {
            return VK_NULL_HANDLE;
        }
    }
    VkCommandBufferBeginInfo commandBufferBeginInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT
    };
    VK_IF_ERROR(device->vkBeginCommandBuffer(commandBuffer, &commandBufferBeginInfo)) {
        renderer->device->vkFreeCommandBuffers(renderer->device->handle, renderer->commandPool, 1, &commandBuffer);
        return VK_NULL_HANDLE;
    }
    renderer->commandBuffer = commandBuffer;
    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_Record(%p): started", renderer);
    return commandBuffer;
}

void VKRenderer_Flush(VKRenderer* renderer) {
    if (renderer == NULL) return;
    VKRenderer_CleanupPendingResources(renderer);
    VKDevice* device = renderer->device;
    size_t pendingPresentations = renderer->pendingPresentation.swapchainHandles.size;

    // Submit pending command buffer and semaphores.
    // Even if there are no commands to be sent, we can submit pending semaphores for presentation synchronization.
    if (renderer->commandBuffer != VK_NULL_HANDLE) {
        VK_IF_ERROR(device->vkEndCommandBuffer(renderer->commandBuffer)) VK_UNHANDLED_ERROR();
        POOL_RETURN(renderer, commandBufferPool, renderer->commandBuffer);
    } else if (pendingPresentations == 0) {
        return;
    }
    uint64_t signalSemaphoreValues[] = {renderer->writeTimestamp, 0};
    renderer->writeTimestamp++;
    VkSemaphore semaphores[] = {
            renderer->timelineSemaphore,
            // We add a presentation semaphore after timestamp increment, so it will be released one step later
            pendingPresentations > 0 ? VKRenderer_AddPendingSemaphore(renderer) : VK_NULL_HANDLE
    };
    VkTimelineSemaphoreSubmitInfo timelineSemaphoreSubmitInfo = {
            .sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO,
            .waitSemaphoreValueCount = 0,
            .pWaitSemaphoreValues = NULL,
            .signalSemaphoreValueCount = pendingPresentations > 0 ? 2 : 1,
            .pSignalSemaphoreValues = signalSemaphoreValues
    };
    VkSubmitInfo submitInfo = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .pNext = &timelineSemaphoreSubmitInfo,
            .waitSemaphoreCount = (uint32_t)renderer->wait.semaphores.size,
            .pWaitSemaphores = renderer->wait.semaphores.data,
            .pWaitDstStageMask = renderer->wait.stages.data,
            .commandBufferCount = renderer->commandBuffer != VK_NULL_HANDLE ? 1 : 0,
            .pCommandBuffers = &renderer->commandBuffer,
            .signalSemaphoreCount = pendingPresentations > 0 ? 2 : 1,
            .pSignalSemaphores = semaphores
    };
    VK_IF_ERROR(device->vkQueueSubmit(device->queue, 1, &submitInfo, VK_NULL_HANDLE)) VK_UNHANDLED_ERROR();
    renderer->commandBuffer = VK_NULL_HANDLE;
    ARRAY_RESIZE(renderer->wait.semaphores, 0);
    ARRAY_RESIZE(renderer->wait.stages, 0);

    // Present pending swapchains
    if (pendingPresentations > 0) {
        ARRAY_RESIZE(renderer->pendingPresentation.results, pendingPresentations);
        ARRAY_RESIZE(renderer->pendingPresentation.fences, pendingPresentations);

        for (uint32_t i = 0; i < (uint32_t)pendingPresentations; ++i) {
            renderer->pendingPresentation.fences.data[i] = VK_NULL_HANDLE;
        }

        VkSwapchainPresentFenceInfoEXT fenceInfo = {
                .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_PRESENT_FENCE_INFO_EXT,
                .swapchainCount = (uint32_t)pendingPresentations,
                .pFences = renderer->pendingPresentation.fences.data,
        };

        VkPresentInfoKHR presentInfo = {
                .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
                .waitSemaphoreCount = 1,
                .pWaitSemaphores = &semaphores[1],
                .swapchainCount = (uint32_t)pendingPresentations,
                .pSwapchains = renderer->pendingPresentation.swapchainHandles.data,
                .pImageIndices = renderer->pendingPresentation.indices.data,
                .pResults = renderer->pendingPresentation.results.data
        };

        if (renderer->device->swapchainMaintenance1Supported) {
            bool ok = true;
            for (uint32_t i = 0; i < (uint32_t)pendingPresentations; ++i) {
                VkFence fence = VK_NULL_HANDLE;
                POOL_TAKE(renderer, fencePool, fence);
                if (fence == VK_NULL_HANDLE) {
                    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_Flush(%p): allocating a new fence for swapchain present tracking", renderer);
                    VkFenceCreateInfo fenceCreateInfo = {
                        .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
                    };
                    VK_IF_ERROR(device->vkCreateFence(device->handle, &fenceCreateInfo, NULL, &fence)) {
                        ok = false;
                        break;
                    }
                } else {
                    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_Flush(%p): reusing a fence for swapchain present tracking", renderer);
                }
                renderer->pendingPresentation.fences.data[i] = fence;
            }

            if (ok) {
                presentInfo.pNext = &fenceInfo;
            } else {
                for (uint32_t i = 0; i < (uint32_t)pendingPresentations; ++i) {
                    VkFence fence = renderer->pendingPresentation.fences.data[i];
                    if (fence != VK_NULL_HANDLE) {
                        device->vkDestroyFence(device->handle, fence, NULL);
                        renderer->pendingPresentation.fences.data[i] = VK_NULL_HANDLE;
                    }
                }
            }
        }

        VkResult presentResult = device->vkQueuePresentKHR(device->queue, &presentInfo);
        VK_IF_ERROR(presentResult) {}

        for (uint32_t i = 0; i < (uint32_t)pendingPresentations; ++i) {
            VkResult result = renderer->pendingPresentation.results.data[i];
            VKSwapchain *swapchain = renderer->pendingPresentation.swapchains.data[i];
            VkFence fence = renderer->pendingPresentation.fences.data[i];

            if (result == VK_SUBOPTIMAL_KHR || result == VK_ERROR_OUT_OF_DATE_KHR) {
                swapchain->isSuboptimal = VK_TRUE;
            }

            if (fence == VK_NULL_HANDLE) {
                // No fence associated, decrease refcount on swapchain now.
                // This ends up being incorrect per Vulkan spec, but without EXT_swapchain_maintenance1,
                // there's no perfectly correct way to handle swapchain recreation anyway.
                VKSwapchain_Release(swapchain);
            }

            if (result < 0) {
                // Error status code, including VK_ERROR_OUT_OF_DATE_KHR
                // no presentation was made, fence needs to be recycled
                if (fence != VK_NULL_HANDLE) {
                    POOL_INSERT(renderer, fencePool, fence);
                    renderer->pendingPresentation.fences.data[i] = VK_NULL_HANDLE;

                    // could not have released in the if statement above, since fence != VK_NULL_HANDLE
                    VKSwapchain_Release(swapchain);
                }
                continue;
            }

            if (fence != VK_NULL_HANDLE) {
                VKPresentedImage presentedImage = {
                    .swapchain = swapchain,
                    .fence = fence,
                    .imageIndex = renderer->pendingPresentation.indices.data[i],
                };
                ARRAY_PUSH_BACK(renderer->presentedImages) = presentedImage;
            }
        }

        ARRAY_RESIZE(renderer->pendingPresentation.swapchainHandles, 0);
        ARRAY_RESIZE(renderer->pendingPresentation.swapchains, 0);
        ARRAY_RESIZE(renderer->pendingPresentation.indices, 0);
    }
    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_Flush(%p): buffers=%d, presentations=%d",
                  renderer, submitInfo.commandBufferCount, pendingPresentations);
}

/**
 * Get Color RGBA components in a format suitable for the current render pass.
 */
static RGBA VKRenderer_GetRGBA(VKSDOps* surface, Color color) {
    return VKUtil_GetRGBA(color, surface->renderPass->pipelineInfo.outAlphaType);
}

/**
 * Record draw command, if there are any pending vertices in the vertex buffer
 */
static void VKRenderer_FlushDraw(VKSDOps* surface) {
    assert(surface != NULL && surface->renderPass != NULL);
    if (surface->renderPass->vertexCount > 0) {
        assert(surface->renderPass->pendingCommands);
        uint32_t verticesPerInstance = surface->renderPass->verticesPerInstance;
        if (verticesPerInstance != 0) {
            surface->device->vkCmdDraw(surface->renderPass->commandBuffer, verticesPerInstance, surface->renderPass->vertexCount, 0, surface->renderPass->firstVertex);
        } else {
            surface->device->vkCmdDraw(surface->renderPass->commandBuffer, surface->renderPass->vertexCount, 1, surface->renderPass->firstVertex, 0);
        }
        surface->renderPass->firstVertex += surface->renderPass->vertexCount;
        surface->renderPass->vertexCount = 0;
    }
}

/**
 * Flush buffer writes, push buffers to the pending queue, reset the drawing state for the surface.
 */
static void VKRenderer_ResetDrawing(VKSDOps* surface) {
    assert(surface != NULL && surface->renderPass != NULL);
    VKRenderer* renderer = surface->device->renderer;
    VKRenderPass* renderPass = surface->renderPass;
    renderPass->state.composite = NO_COMPOSITE;
    renderPass->state.shader = NO_SHADER;
    renderPass->constantsModCount = 0;
    renderPass->transformModCount = 0;
    renderPass->textureSourceModCount = 0;
    renderPass->firstVertex = 0;
    renderPass->vertexCount = 0;
    renderPass->verticesPerInstance = 0;
    renderPass->vertexBufferWriting = (BufferWritingState) { NULL, 0, VK_FALSE };
    renderPass->maskFillBufferWriting = (BufferWritingState) { NULL, 0, VK_FALSE };
    if (renderPass->flushRanges.size > 0) {
        VK_IF_ERROR(surface->device->vkFlushMappedMemoryRanges(surface->device->handle,
            (uint32_t)renderPass->flushRanges.size, renderPass->flushRanges.data)) {}
        ARRAY_RESIZE(renderPass->flushRanges, 0);
    }
    size_t vertexBufferCount = renderPass->vertexBuffers.size;
    size_t maskFillBufferCount = renderPass->maskFillBuffers.size;
    size_t cleanupQueueCount = renderPass->cleanupQueue.size;
    for (uint32_t i = 0; i < vertexBufferCount; i++) {
        POOL_RETURN(renderer, vertexBufferPool, renderPass->vertexBuffers.data[i]);
    }
    for (uint32_t i = 0; i < maskFillBufferCount; i++) {
        POOL_RETURN(renderer, maskFillBufferPool, renderPass->maskFillBuffers.data[i]);
    }
    for (uint32_t i = 0; i < cleanupQueueCount; i++) {
        POOL_RETURN(renderer, cleanupQueue, renderPass->cleanupQueue.data[i]);
    }
    ARRAY_RESIZE(renderPass->vertexBuffers, 0);
    ARRAY_RESIZE(renderPass->maskFillBuffers, 0);
    ARRAY_RESIZE(renderPass->cleanupQueue, 0);

    // Update dependencies on used surfaces.
    for (uint32_t i = 0, surfaces = (uint32_t) renderPass->usedSurfaces.size; i < surfaces; i++) {
        VKSDOps* usedSurface = renderPass->usedSurfaces.data[i];
        uint32_t newSize = 0, oldSize = (uint32_t) usedSurface->dependentSurfaces.size;
        for (uint32_t j = 0; j < oldSize; j++) {
            VKSDOps* s = usedSurface->dependentSurfaces.data[j];
            if (s != surface) usedSurface->dependentSurfaces.data[newSize++] = s;
        }
        if (newSize != oldSize) ARRAY_RESIZE(usedSurface->dependentSurfaces, newSize);
    }
    ARRAY_RESIZE(renderPass->usedSurfaces, 0);
}

/**
 * Flush render passes depending on a given surface.
 * This function must be called before mutating a surface
 * because there may be pending render passes reading from that surface.
 */
static void VKRenderer_FlushDependentRenderPasses(VKSDOps* surface) {
    // We're going to clear dependentSurfaces in the end anyway,
    // so temporarily reset it to NULL to save on removing flushed render passes one-by-one.
    ARRAY(VKSDOps*) deps = { .as_untyped = surface->dependentSurfaces.as_untyped };
    surface->dependentSurfaces.as_untyped = (untyped_array_t){0};
    uint32_t size = (uint32_t) deps.size;
    if (size > 0) J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_FlushDependentRenderPasses(%p): %d", surface, size);
    for (uint32_t i = 0; i < size; i++) {
        VKRenderer_FlushRenderPass(deps.data[i]);
    }
    ARRAY_RESIZE(deps, 0);
    surface->dependentSurfaces.as_untyped = deps.as_untyped;
}

/**
 * Discard all recorded commands for the render pass.
 */
static void VKRenderer_DiscardRenderPass(VKSDOps* surface) {
    assert(surface != NULL && surface->renderPass != NULL);
    if (surface->renderPass->pendingCommands) {
        assert(surface->device != NULL);
        VK_IF_ERROR(surface->device->vkResetCommandBuffer(surface->renderPass->commandBuffer, 0)) VK_UNHANDLED_ERROR();
        surface->renderPass->pendingCommands = VK_FALSE;
        VKRenderer_ResetDrawing(surface);
        J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_DiscardRenderPass(%p)", surface);
    }
}

void VKRenderer_DestroyRenderPass(VKSDOps* surface) {
    assert(surface != NULL);
    VKDevice* device = surface->device;
    // Wait while surface & related resources are being used by the device.
    if (device != NULL) {
        VKRenderer_FlushDependentRenderPasses(surface);
        if (surface->lastTimestamp == device->renderer->writeTimestamp) {
            VKRenderer_Flush(device->renderer);
        }
        VKRenderer_Wait(device->renderer, surface->lastTimestamp);
    }
    if (surface->renderPass == NULL) return;
    if (device != NULL && device->renderer != NULL) {
        VKRenderer_DiscardRenderPass(surface);
        // Release resources.
        device->vkDestroyFramebuffer(device->handle, surface->renderPass->framebuffer, NULL);
        if (surface->renderPass->commandBuffer != VK_NULL_HANDLE) {
            POOL_RETURN(device->renderer, secondaryCommandBufferPool, surface->renderPass->commandBuffer);
        }
        ARRAY_FREE(surface->renderPass->flushRanges);
        ARRAY_FREE(surface->renderPass->vertexBuffers);
        ARRAY_FREE(surface->renderPass->maskFillBuffers);
        ARRAY_FREE(surface->renderPass->cleanupQueue);
        ARRAY_FREE(surface->renderPass->usedSurfaces);
    }
    free(surface->renderPass);
    surface->renderPass = NULL;
    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_DestroyRenderPass(%p)", surface);
}

/**
 * Initialize surface and render pass state.
 * It may execute pending resize request and re-initialize surface resources,
 * so it must only be called between frames.
 */
static VkBool32 VKRenderer_InitRenderPass(VKSDOps* surface) {
    assert(surface != NULL && (surface->renderPass == NULL || !surface->renderPass->pendingCommands));

    // Initialize surface image.
    if (!VKSD_ConfigureImageSurface(surface)) return VK_FALSE;

    if (surface->renderPass != NULL) return VK_TRUE;

    VKDevice* device = surface->device;
    VKRenderer* renderer = device->renderer;
    VKRenderPass* renderPass = surface->renderPass = malloc(sizeof(VKRenderPass));
    VK_RUNTIME_ASSERT(renderPass);
    (*renderPass) = (VKRenderPass) {
            .state = {
                .stencilMode = STENCIL_MODE_NONE,
                .dstOpaque = VKSD_IsOpaque(surface),
                .inAlphaType = ALPHA_TYPE_UNKNOWN,
                .composite = NO_COMPOSITE,
                .shader = NO_SHADER
            },
            .constantsModCount = 0,
            .transformModCount = 0,
            .clipModCount = 0,
            .textureSourceModCount = 0,
            .pendingFlush = VK_FALSE,
            .pendingCommands = VK_FALSE,
            .pendingClear = VK_FALSE,
    };

    // Initialize pipelines. They are cached until surface format changes.
    if (renderPass->context == NULL) {
        renderPass->context = VKPipelines_GetRenderPassContext(renderer->pipelineContext, surface->image->format);
    }

    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_InitRenderPass(%p)", surface);
    return VK_TRUE;
}

static void VKRenderer_CleanupFramebuffer(VKDevice* device, void* data) {
    device->vkDestroyFramebuffer(device->handle, (VkFramebuffer) data, NULL);
    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_CleanupFramebuffer(%p)", data);
}

/**
 * Initialize surface framebuffer.
 * This function can be called between render passes of a single frame, unlike VKRenderer_InitRenderPass.
 */
static void VKRenderer_InitFramebuffer(VKSDOps* surface) {
    assert(surface != NULL && surface->device != NULL && surface->renderPass != NULL);
    VKDevice* device = surface->device;
    VKRenderPass* renderPass = surface->renderPass;

    if (renderPass->state.stencilMode == STENCIL_MODE_NONE && surface->stencil != NULL) {
        // Queue outdated color-only framebuffer for destruction.
        POOL_RETURN(device->renderer, cleanupQueue,
            ((VKCleanupEntry) { VKRenderer_CleanupFramebuffer, renderPass->framebuffer }));
        renderPass->framebuffer = VK_NULL_HANDLE;
        renderPass->state.stencilMode = STENCIL_MODE_OFF;
    }

    // Initialize framebuffer.
    if (renderPass->framebuffer == VK_NULL_HANDLE) {
        renderPass->renderPass = renderPass->context->renderPass[surface->stencil != NULL];
        VkImageView views[] = { VKImage_GetView(device, surface->image, surface->image->format, 0), VK_NULL_HANDLE };
        VkFramebufferCreateInfo framebufferCreateInfo = {
                .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
                .renderPass = renderPass->renderPass,
                .attachmentCount = 1,
                .pAttachments = views,
                .width = surface->image->extent.width,
                .height = surface->image->extent.height,
                .layers = 1
        };
        if (surface->stencil != NULL) {
            framebufferCreateInfo.attachmentCount = 2;
            views[1] = VKImage_GetView(device, surface->stencil, surface->stencil->format, 0);
        }
        VK_IF_ERROR(device->vkCreateFramebuffer(device->handle, &framebufferCreateInfo, NULL,
                                                &renderPass->framebuffer)) VK_UNHANDLED_ERROR();

        J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_InitFramebuffer(%p)", surface);
    }
}

/**
 * Begin render pass for the surface.
 */
static void VKRenderer_BeginRenderPass(VKSDOps* surface) {
    assert(surface != NULL && surface->renderPass != NULL && !surface->renderPass->pendingCommands);
    VKRenderer_FlushDependentRenderPasses(surface);
    VKRenderer_InitFramebuffer(surface);
    // We may have a pending flush, which is already obsolete.
    surface->renderPass->pendingFlush = VK_FALSE;
    VKDevice* device = surface->device;
    VKRenderer* renderer = device->renderer;

    // Initialize command buffer.
    VkCommandBuffer commandBuffer = surface->renderPass->commandBuffer;
    if (commandBuffer == VK_NULL_HANDLE) {
        POOL_TAKE(renderer, secondaryCommandBufferPool, commandBuffer);
        if (commandBuffer == VK_NULL_HANDLE) {
            VkCommandBufferAllocateInfo allocInfo = {
                    .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                    .commandPool = renderer->commandPool,
                    .level = VK_COMMAND_BUFFER_LEVEL_SECONDARY,
                    .commandBufferCount = 1
            };
            VK_IF_ERROR(renderer->device->vkAllocateCommandBuffers(renderer->device->handle, &allocInfo, &commandBuffer)) {
                VK_UNHANDLED_ERROR();
            }
        }
        surface->renderPass->commandBuffer = commandBuffer;
    }

    // Begin recording render pass commands.
    VkCommandBufferInheritanceInfo inheritanceInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_INHERITANCE_INFO,
            .renderPass = surface->renderPass->renderPass,
            .subpass = 0,
            .framebuffer = surface->renderPass->framebuffer
    };
    VkCommandBufferBeginInfo commandBufferBeginInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT | VK_COMMAND_BUFFER_USAGE_RENDER_PASS_CONTINUE_BIT,
            .pInheritanceInfo = &inheritanceInfo
    };
    VK_IF_ERROR(device->vkBeginCommandBuffer(commandBuffer, &commandBufferBeginInfo)) {
        renderer->device->vkFreeCommandBuffers(renderer->device->handle, renderer->commandPool, 1, &commandBuffer);
        VK_UNHANDLED_ERROR();
    }

    if (surface->renderPass->pendingClear) {
        Color bgColor = VKUtil_DecodeJavaColor(0xFFFFFF, ALPHA_TYPE_STRAIGHT);
        VkClearAttachment clearAttachment = {
                .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT,
                .colorAttachment = 0,
                .clearValue = VKRenderer_GetRGBA(surface, bgColor).vkClearValue
        };
        if (VKSD_IsOpaque(surface)) clearAttachment.clearValue.color.float32[3] = 1.0f;
        VkClearRect clearRect = {
                .rect = {{0, 0}, surface->image->extent},
                .baseArrayLayer = 0,
                .layerCount = 1
        };
        device->vkCmdClearAttachments(commandBuffer, 1, &clearAttachment, 1, &clearRect);
        surface->renderPass->pendingClear = VK_FALSE;
    }

    // Set viewport.
    VkViewport viewport = {
            .x = 0.0f,
            .y = 0.0f,
            .width = (float) surface->image->extent.width,
            .height = (float) surface->image->extent.height,
            .minDepth = 0.0f,
            .maxDepth = 1.0f
    };
    device->vkCmdSetViewport(commandBuffer, 0, 1, &viewport);

    surface->renderPass->pendingCommands = VK_TRUE;
    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_BeginRenderPass(%p)", surface);
}

/**
 * End render pass for the surface and record it into the primary command buffer,
 * which will be executed on the next VKRenderer_Flush.
 */
VkBool32 VKRenderer_FlushRenderPass(VKSDOps* surface) {
    assert(surface != NULL);
    // If pendingFlush is TRUE, pendingCommands must be FALSE
    assert(surface->renderPass == NULL || !surface->renderPass->pendingFlush || !surface->renderPass->pendingCommands);
    // Note that we skip render pass initialization, if we have pending flush,
    // which means that we missed the last flush, but didn't start a new render pass yet.
    // So now we are going to catch up the last frame, and don't need reconfiguration.
    // We also skip initialization if we have pending commands, because that means we are in the middle of frame.
    if (surface->renderPass == NULL || (!surface->renderPass->pendingCommands && !surface->renderPass->pendingFlush)) {
        if (!VKRenderer_InitRenderPass(surface)) return VK_FALSE;
        // Check for pendingClear after VKRenderer_InitRenderPass, it may be set after reconfiguration.
        if (!surface->renderPass->pendingClear) return VK_FALSE;
    }
    assert(surface->renderPass != NULL);

    VKRenderer_FlushDraw(surface);
    VkBool32 hasCommands = surface->renderPass->pendingCommands, clear = surface->renderPass->pendingClear;
    if(!hasCommands && !clear) return VK_FALSE;
    VKDevice* device = surface->device;
    VKRenderer* renderer = device->renderer;
    VkCommandBuffer cb = VKRenderer_Record(renderer);

    // Update timestamps on used surfaces.
    surface->lastTimestamp = renderer->writeTimestamp;
    for (uint32_t i = 0, surfaces = (uint32_t) surface->renderPass->usedSurfaces.size; i < surfaces; i++) {
        surface->renderPass->usedSurfaces.data[i]->lastTimestamp = renderer->writeTimestamp;
    }

    // Insert barriers to prepare surface for rendering.
    VkImageMemoryBarrier barriers[2];
    VKBarrierBatch barrierBatch = { 0 };
    VKImage_AddBarrier(barriers, &barrierBatch, surface->image,
                       VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                       VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                       VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
    if (surface->stencil != NULL) {
        VKImage_AddBarrier(barriers, &barrierBatch, surface->stencil,
                           VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                           VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                           VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
    }
    VKRenderer_RecordBarriers(renderer, NULL, NULL, barriers, &barrierBatch);

    // If there is a pending clear, record it into render pass.
    if (clear) VKRenderer_BeginRenderPass(surface);
    // Begin render pass.
    VkRenderPassBeginInfo renderPassInfo = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = surface->renderPass->renderPass,
            .framebuffer = surface->renderPass->framebuffer,
            .renderArea = (VkRect2D) {{0, 0}, surface->image->extent},
            .clearValueCount = 0,
            .pClearValues = NULL
    };
    device->vkCmdBeginRenderPass(cb, &renderPassInfo, VK_SUBPASS_CONTENTS_SECONDARY_COMMAND_BUFFERS);

    // Execute render pass commands.
    if (surface->renderPass->pendingCommands) {
        surface->renderPass->pendingCommands = VK_FALSE;
        VK_IF_ERROR(device->vkEndCommandBuffer(surface->renderPass->commandBuffer)) VK_UNHANDLED_ERROR();
        device->vkCmdExecuteCommands(cb, 1, &surface->renderPass->commandBuffer);
        POOL_RETURN(renderer, secondaryCommandBufferPool, surface->renderPass->commandBuffer);
        surface->renderPass->commandBuffer = VK_NULL_HANDLE;
    }

    device->vkCmdEndRenderPass(cb);
    VKRenderer_ResetDrawing(surface);
    J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_FlushRenderPass(%p): hasCommands=%d, clear=%d", surface, hasCommands, clear);
    return VK_TRUE;
}

void VKRenderer_FlushSurface(VKSDOps* surface) {
    assert(surface != NULL);
    if (!VKRenderer_FlushRenderPass(surface)) return;
    surface->renderPass->pendingFlush = VK_FALSE;

    // If this is a swapchain surface, we need to blit the content onto it and queue it for presentation.
    if (surface->drawableType == VKSD_WINDOW) {
        VKWinSDOps* win = (VKWinSDOps*) surface;

        // Configure window surface.
        if (!VKSD_ConfigureWindowSurface(win)) {
            // Surface is not ready, try again later.
            surface->renderPass->pendingFlush = VK_TRUE;
            return;
        }

        VKDevice* device = surface->device;
        VKRenderer* renderer = device->renderer;
        VkCommandBuffer cb = VKRenderer_Record(renderer);
        surface->lastTimestamp = renderer->writeTimestamp;

        // Acquire swapchain image.
        VkSemaphore acquireSemaphore = VKRenderer_AddPendingSemaphore(renderer);
        ARRAY_PUSH_BACK(renderer->wait.semaphores) = acquireSemaphore;
        ARRAY_PUSH_BACK(renderer->wait.stages) = VK_PIPELINE_STAGE_TRANSFER_BIT; // Acquire image before blitting content onto swapchain

        uint32_t imageIndex;
        VkResult acquireImageResult = device->vkAcquireNextImageKHR(device->handle, win->swapchain->handle, UINT64_MAX,
                                                                    acquireSemaphore, VK_NULL_HANDLE, &imageIndex);
        if (acquireImageResult != VK_SUCCESS && acquireImageResult != VK_SUBOPTIMAL_KHR) {
            VK_IF_ERROR(acquireImageResult) {
                // Failed, try again later.
                surface->renderPass->pendingFlush = VK_TRUE;
                return;
            }
        }

        // Insert barriers to prepare both main (src) and swapchain (dst) images for blit.
        {
            VkImageMemoryBarrier barriers[2] = {{
                    .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                    .srcAccessMask = 0,
                    .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                    .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
                    .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                    .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                    .image = win->swapchain->images.data[imageIndex],
                    .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 }
            }};
            VKBarrierBatch barrierBatch = {1, surface->image->lastStage | VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT};
            VKImage_AddBarrier(barriers, &barrierBatch, surface->image, VK_PIPELINE_STAGE_TRANSFER_BIT,
                               VK_ACCESS_TRANSFER_READ_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            VKRenderer_RecordBarriers(renderer, NULL, NULL, barriers, &barrierBatch);
        }

        // Do blit.
        VkImageBlit blit = {
                .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
                .srcOffsets[0] = {0, 0, 0},
                .srcOffsets[1] = {(int)surface->image->extent.width, (int)surface->image->extent.height, 1},
                .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
                .dstOffsets[0] = {0, 0, 0},
                .dstOffsets[1] = {(int)surface->image->extent.width, (int)surface->image->extent.height, 1},
        };
        device->vkCmdBlitImage(cb,
                               surface->image->handle, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                               win->swapchain->images.data[imageIndex], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                               1, &blit, VK_FILTER_NEAREST);

        // Insert barrier to prepare swapchain image for presentation.
        {
            VkImageMemoryBarrier barrier = {
                    .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                    .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                    .dstAccessMask = 0,
                    .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    .newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                    .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                    .image = win->swapchain->images.data[imageIndex],
                    .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 }
            };
            device->vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, 0, NULL, 0, NULL, 1, &barrier);
        }

        // Add pending presentation request.
        ARRAY_PUSH_BACK(renderer->pendingPresentation.swapchains) = VKSwapchain_Retain(win->swapchain);
        ARRAY_PUSH_BACK(renderer->pendingPresentation.swapchainHandles) = win->swapchain->handle;
        ARRAY_PUSH_BACK(renderer->pendingPresentation.indices) = imageIndex;
        J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_FlushSurface(%p): queued for presentation", surface);
    }
}

void VKRenderer_ConfigureSurface(VKSDOps* surface, VkExtent2D extent, VKDevice* device) {
    assert(surface != NULL);
    surface->requestedExtent = extent;
    surface->requestedDevice = device;

    // We must end the current render pass right now,
    // otherwise the current render pass would continue accepting draws
    // (that, from the point of view of Java, should be drawn onto the new image)
    // and then silently discard them when recreating the image later.
    // This would lead to presenting unpainted regions of the new surface - see JBR-10486, JBR-10448.
    // Simply preserving the contents of the old image between resizes
    // is not enough, because Java might expect to have a LARGER image right after configure.
    VKRenderer_FlushRenderPass(surface);

    // We must only do pending flush between frames.
    if (surface->renderPass != NULL && surface->renderPass->pendingFlush)  {
        if (surface->renderPass->pendingCommands) {
            // New frame has already started, reset flag.
            surface->renderPass->pendingFlush = VK_FALSE;
        } else {
            // New frame has not begun yet, flush.
            J2dRlsTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_ConfigureSurface(%p): pending flush", surface);
            VKRenderer_FlushSurface(surface);
        }
    }
}

/**
 * Allocate bytes for writing into buffer. Returned state contains:
 * - state.data   - pointer to the beginning of buffer, or NULL, if there is no buffer yet.
 * - state.offset - writing offset into the buffer data, or 0, if there is no buffer yet.
 * - state.bound  - whether corresponding buffer is bound to the command buffer,
 *                  caller is responsible for checking this value and setting up & binding the buffer.
 * - elements     - number of actually allocated elements.
 */
BufferWriting VKRenderer_AllocateBufferData(VKSDOps* surface, BufferWritingState* writingState,
                                            VkDeviceSize elements, VkDeviceSize elementSize,
                                            VkDeviceSize maxBufferSize) {
    assert(surface != NULL && surface->renderPass != NULL && writingState != NULL);
    assert(elementSize <= maxBufferSize);
    VkDeviceSize totalSize = elements * elementSize;
    BufferWriting result = { *writingState, elements };
    writingState->offset += totalSize;
    if (writingState->offset > maxBufferSize) { // Overflow.
        if (result.state.offset + elementSize > maxBufferSize) {
            // Cannot fit a single element, flush drawing commands and take another buffer.
            VKRenderer_FlushDraw(surface);
            result.state.offset = 0;
            result.state.bound = VK_FALSE;
            result.state.data = NULL;
        }
        // Calculate the number of remaining elements we can fit.
        result.elements = (maxBufferSize - result.state.offset) / elementSize;
        assert(result.elements > 0);
        if (result.elements > elements) result.elements = elements;
        writingState->offset = result.state.offset + result.elements * elementSize;
    }
    writingState->bound = VK_TRUE; // We assume the caller will check the result and bind the buffer right away!
    return result;
}

/**
 * Allocate vertices from the vertex buffer, returning the number of allocated primitives (>0).
 * VKRenderer_Validate must have been called before.
 * This function must not be used directly, use VK_DRAW macro instead.
 * This function must be called after all dynamic allocation functions,
 * which can invalidate the drawing state, e.g., VKRenderer_AllocateMaskFillBytes.
 */
static uint32_t VKRenderer_AllocateVertices(uint32_t primitives, uint32_t vertices, size_t vertexSize, size_t verticesPerInstance, void** result) {
    assert(vertices > 0 && vertexSize > 0);
    assert(vertexSize * vertices <= VERTEX_BUFFER_SIZE);
    VKSDOps* surface = VKRenderer_GetContext()->surface;

    // vkCmdDraw parameters depend on verticesPerInstance, must flush when changed
    if (verticesPerInstance != surface->renderPass->verticesPerInstance) {
        VKRenderer_FlushDraw(surface);
        surface->renderPass->verticesPerInstance = verticesPerInstance;
    }

    BufferWriting writing = VKRenderer_AllocateBufferData(
            surface, &surface->renderPass->vertexBufferWriting, primitives, vertices * vertexSize, VERTEX_BUFFER_SIZE);
    if (!writing.state.bound) {
        if (writing.state.data == NULL) {
            VKBuffer buffer = VKRenderer_GetVertexBuffer(surface->device->renderer);
            ARRAY_PUSH_BACK(surface->renderPass->vertexBuffers) = buffer;
            ARRAY_PUSH_BACK(surface->renderPass->flushRanges) = buffer.range;
            surface->renderPass->vertexBufferWriting.data = writing.state.data = buffer.data;
        }
        assert(surface->renderPass->vertexBuffers.size > 0);
        surface->renderPass->firstVertex = surface->renderPass->vertexCount = 0;
        surface->device->vkCmdBindVertexBuffers(surface->renderPass->commandBuffer, 0, 1,
                                                &(ARRAY_LAST(surface->renderPass->vertexBuffers).handle), &writing.state.offset);
    }
    surface->renderPass->vertexCount += writing.elements * vertices;
    *((uint8_t**) result) = (uint8_t*) writing.state.data + writing.state.offset;
    return writing.elements;
}

/**
 * Allocate vertices from the vertex buffer, returning the number of allocated primitives (>0).
 * VKRenderer_Validate must have been called before.
 * This function must be called after all dynamic allocation functions,
 * which can invalidate the drawing state, e.g., VKRenderer_AllocateMaskFillBytes.
 */
#define VK_DRAW(VERTICES, PRIMITIVE_COUNT, VERTEX_COUNT) \
    VKRenderer_AllocateVertices((PRIMITIVE_COUNT), (VERTEX_COUNT), sizeof((VERTICES)[0]), 0, (void**) &(VERTICES))

/**
* Allocate instances from the vertex buffer, returning the number of allocated instances (>0).
* VKRenderer_Validate must have been called before.
* This function must be called after all dynamic allocation functions,
* which can invalidate the drawing state, e.g., VKRenderer_AllocateMaskFillBytes.
*/
#define VK_DRAW_INSTANCES(INSTANCES, INSTANCE_COUNT, VERTICES_PER_INSTANCE) \
    VKRenderer_AllocateVertices((INSTANCE_COUNT), 1, sizeof((INSTANCES)[0]), (VERTICES_PER_INSTANCE), (void**) &(INSTANCES))


/**
 * Allocate bytes from mask fill buffer. VKRenderer_Validate must have been called before.
 * This function cannot take more bytes than fits into single mask fill buffer at once.
 * Caller must write data at the returned pointer BufferWritingState.data
 * and take into account BufferWritingState.offset from the beginning of the bound buffer.
 * This function can invalidate drawing state, always call it before VK_DRAW.
 */
static BufferWritingState VKRenderer_AllocateMaskFillBytes(uint32_t size) {
    // assert(size > 0); // size can be 0 when binding the buffer without allocating any data.
    assert(size <= MASK_FILL_BUFFER_SIZE);
    VKSDOps* surface = VKRenderer_GetContext()->surface;
    BufferWritingState state = VKRenderer_AllocateBufferData(
            surface, &surface->renderPass->maskFillBufferWriting, 1, size, MASK_FILL_BUFFER_SIZE).state;
    if (!state.bound) {
        if (state.data == NULL) {
            VKTexelBuffer buffer = VKRenderer_GetMaskFillBuffer(surface->device->renderer);
            ARRAY_PUSH_BACK(surface->renderPass->maskFillBuffers) = buffer;
            ARRAY_PUSH_BACK(surface->renderPass->flushRanges) = buffer.buffer.range;
            surface->renderPass->maskFillBufferWriting.data = state.data = buffer.buffer.data;
        }
        assert(surface->renderPass->maskFillBuffers.size > 0);
        surface->device->vkCmdBindDescriptorSets(surface->renderPass->commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS,
                                                 surface->device->renderer->pipelineContext->maskFillPipelineLayout,
                                                 0, 1, &ARRAY_LAST(surface->renderPass->maskFillBuffers).descriptorSet, 0, NULL);
    }
    state.data = (void*) ((uint8_t*) state.data + state.offset);
    return state;
}

static void VKRenderer_PushUserTransform(VKSDOps* surface, const VKTransform* userTransform) {
    // Calculate device -> NDC transform.
    VKTransform transform = {
        2.0f / (float) surface->image->extent.width, 0.0f, -1.0f,
        0.0f, 2.0f / (float) surface->image->extent.height, -1.0f
    };
    // Combine it with user transform.
    VKUtil_ConcatenateTransform(&transform, userTransform);
    // Push the transform into shader.
    surface->device->vkCmdPushConstants(
            surface->renderPass->commandBuffer,
            surface->device->renderer->pipelineContext->commonPipelineLayout,
            VK_SHADER_STAGE_VERTEX_BIT, 0, sizeof(VKTransform), &transform
    );
}

static void VKRenderer_ValidateTransform() {
    VKRenderingContext* context = VKRenderer_GetContext();
    assert(context->surface != NULL);
    VKSDOps* surface = context->surface;
    VKRenderPass* renderPass = surface->renderPass;
    if (renderPass->transformModCount != context->transformModCount) {
        J2dTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_ValidateTransform: updating transform");
        VKRenderer_FlushDraw(surface);
        VKRenderer_PushUserTransform(surface, &context->constants.transform);
        renderPass->transformModCount = context->transformModCount;
    }
}

static void VKRenderer_ValidateConstants() {
    VKRenderingContext* context = VKRenderer_GetContext();
    assert(context->surface != NULL);
    VKSDOps* surface = context->surface;
    VKRenderPass* renderPass = surface->renderPass;
    // Update constants, ignoring clip and color shaders.
    if (renderPass->constantsModCount != context->constantsModCount &&
        renderPass->state.shader != SHADER_CLIP && renderPass->state.shader != SHADER_COLOR) {
        J2dTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_ValidateConstants: updating constants");
        VKRenderer_FlushDraw(surface);
        renderPass->constantsModCount = context->constantsModCount;
        surface->device->vkCmdPushConstants(
                renderPass->commandBuffer,
                surface->device->renderer->pipelineContext->commonPipelineLayout,
                VK_SHADER_STAGE_FRAGMENT_BIT, PUSH_CONSTANTS_OFFSET, PUSH_CONSTANTS_SIZE, &context->constants.composite
        );
    }
}


// Resolve context.textureSource.surface to get a complete textureSource.
// Returns VK_FALSE when the draw must be skipped.
static VkBool32 VKRenderer_ResolveTextureSource(VKImage** outImage, VKPackedSwizzle* outSwizzle) {
    VKSDOps* surface = context.surface;
    assert(surface != NULL && surface->renderPass != NULL && surface->renderPass->pendingCommands);

    VKSDOps* textureSurface = context.textureSource.surface;
    if (textureSurface == NULL) {
        // No surface to resolve, image is manually set.
        if (context.textureSource.image == NULL) {
            J2dRlsTraceLn(J2D_TRACE_WARNING, "VKRenderer_ResolveTextureSource: both surface and image unset");
            return VK_FALSE;
        }

        *outImage = context.textureSource.image;
        *outSwizzle = context.textureSource.swizzle;
    } else {
        if (textureSurface == surface) {
            // Self-blits are not supported
            J2dRlsTraceLn(J2D_TRACE_WARNING, "VKRenderer_ResolveTextureSource: textureSurface is the same as the destination (%p)", textureSurface);
            return VK_FALSE;
        }
        // textureSurface's render pass should have been flushed in VKRenderer_Validate
        assert(textureSurface->renderPass == NULL || !textureSurface->renderPass->pendingCommands);
        if (textureSurface->image == NULL) {
            J2dRlsTraceLn(J2D_TRACE_WARNING, "VKRenderer_ResolveTextureSource: textureSurface has no image (%p)", textureSurface);
            return VK_FALSE;
        }
        if (textureSurface->device != surface->device) {
            J2dRlsTraceLn(J2D_TRACE_ERROR, "VKRenderer_ResolveTextureSource: textureSurface is on another device (%p)", textureSurface);
            return VK_FALSE;
        }

        VKRenderer_AddSurfaceDependency(textureSurface, surface);

        *outImage = textureSurface->image;
        *outSwizzle = VKSD_GetSamplingSwizzle(textureSurface);
    }

    VkImageMemoryBarrier barrier;
    VKBarrierBatch barrierBatch = {0};
    VKImage_AddBarrier(&barrier, &barrierBatch, *outImage,
                       VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                       VK_ACCESS_SHADER_READ_BIT,
                       VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    VKRenderer_RecordBarriers(surface->device->renderer, NULL, NULL, &barrier, &barrierBatch);

    return VK_TRUE;
}

// returns VK_FALSE if the draw should be skipped (texture unavailable)
static VkBool32 VKRenderer_ValidateTextureSource() {
    VKSDOps* surface = context.surface;
    assert(surface != NULL);
    VKRenderPass* renderPass = surface->renderPass;
    assert(renderPass != NULL);
    VKDevice* device = surface->device;
    assert(device != NULL);

    if ((renderPass->state.shader & SHADER_ENUM_BASE_MASK) != SHADER_TEXTURE) return VK_TRUE;
    if (renderPass->textureSourceModCount == context.textureSourceModCount) return VK_TRUE;

    VKImage* textureImage;
    VKPackedSwizzle textureSwizzle;
    if (!VKRenderer_ResolveTextureSource(&textureImage, &textureSwizzle)) return VK_FALSE;
    assert(textureImage != NULL);

    VKRenderer_FlushDraw(surface);

    // Bind image & sampler descriptor sets.
    VkDescriptorSet descriptorSets[] = {
        VKImage_GetDescriptorSet(device, textureImage, textureImage->format, textureSwizzle),
        VKSamplers_GetDescriptorSet(device, &device->renderer->pipelineContext->samplers, context.textureSource.filter, context.textureSource.addressing)
    };
    device->vkCmdBindDescriptorSets(surface->renderPass->commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS,
                                    device->renderer->pipelineContext->texturePipelineLayout, 1, 2, descriptorSets, 0, NULL);

    renderPass->textureSourceModCount = context.textureSourceModCount;
    return VK_TRUE;
}

/**
 * Setup stencil attachment according to the context clip state.
 * If there is a clip shape, attachment is cleared with "fail" value and then
 * pixels inside the clip shape are set to "pass".
 * If there is no clip shape, whole attachment is cleared with "pass" value.
 */
static void VKRenderer_SetupStencil() {
    VKRenderingContext* context = VKRenderer_GetContext();
    assert(context != NULL && context->surface != NULL && context->surface->renderPass != NULL);
    VKSDOps* surface = context->surface;
    VKRenderPass* renderPass = surface->renderPass;
    VkCommandBuffer cb = renderPass->commandBuffer;
    VKRenderer_FlushDraw(surface);

    if (VK_IS_NEQ_TRANSFORM(&context->constants.transform, &J2D_VK_ID_TRANSFORM)) {
        // Temporarily reset the transform to ID,
        // because clip vertices should not be affected by the transform.
        VKRenderer_PushUserTransform(surface, &J2D_VK_ID_TRANSFORM);
        renderPass->transformModCount = 0; // mark invalid for the next VKRenderer_Validate() call
    } else {
        // context transform is already ID, validate as usual
        VKRenderer_ValidateTransform();
    }

    // Clear stencil attachment.
    VkClearAttachment clearAttachment = {
            .aspectMask = VK_IMAGE_ASPECT_STENCIL_BIT,
            .clearValue.depthStencil.stencil = context->clipSpanVertices.size > 0 ?
                                               CLIP_STENCIL_EXCLUDE_VALUE : CLIP_STENCIL_INCLUDE_VALUE
    };
    VkClearRect clearRect = {
            .rect = {{0, 0}, surface->stencil->extent},
            .baseArrayLayer = 0,
            .layerCount = 1
    };
    surface->device->vkCmdClearAttachments(cb, 1, &clearAttachment, 1, &clearRect);

    // Bind the clip pipeline.
    surface->device->vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS,
        VKPipelines_GetPipelineInfo(surface->renderPass->context, (VKPipelineDescriptor) {
            .stencilMode = STENCIL_MODE_ON,
            .dstOpaque = VK_TRUE,
            .inAlphaType = ALPHA_TYPE_UNKNOWN,
            .composite = NO_COMPOSITE,
            .shader = SHADER_CLIP,
            .shaderVariant = NO_SHADER_VARIANT,
            .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST
        }).pipeline);
    // Reset vertex buffer binding.
    renderPass->vertexBufferWriting.bound = VK_FALSE;

    // Rasterize clip spans.
    uint32_t primitiveCount = (uint32_t)(context->clipSpanVertices.size / 3);
    VKIntVertex* vs;
    for (uint32_t primitivesDrawn = 0; primitivesDrawn < primitiveCount;) {
        uint32_t currentDraw = VK_DRAW(vs, primitiveCount - primitivesDrawn, 3);
        memcpy(vs, context->clipSpanVertices.data + primitivesDrawn * 3, currentDraw * 3 * sizeof(VKIntVertex));
        primitivesDrawn += currentDraw;
    }
    VKRenderer_FlushDraw(surface);

    // Reset pipeline state.
    renderPass->state.shader = NO_SHADER;
}

void VKRenderer_ExecOnCleanup(VKSDOps* surface, VKCleanupHandler handler, void* data) {
    ARRAY_PUSH_BACK(surface->renderPass->cleanupQueue) = (VKCleanupEntry) { handler, data };
}

void VKRenderer_FlushMemory(VKSDOps* surface, VkMappedMemoryRange range) {
    ARRAY_PUSH_BACK(surface->renderPass->flushRanges) = range;
}

void VKRenderer_RecordBarriers(VKRenderer* renderer,
                               VkBufferMemoryBarrier* bufferBarriers, VKBarrierBatch* bufferBatch,
                               VkImageMemoryBarrier* imageBarriers, VKBarrierBatch* imageBatch) {
    assert(renderer != NULL && renderer->device != NULL);
    if ((bufferBatch == NULL || bufferBatch->barrierCount == 0) &&
        (imageBatch == NULL || imageBatch->barrierCount == 0)) return;
    VkPipelineStageFlags srcStages = (bufferBatch != NULL ? bufferBatch->srcStages : 0) | (imageBatch != NULL ? imageBatch->srcStages : 0);
    VkPipelineStageFlags dstStages = (bufferBatch != NULL ? bufferBatch->dstStages : 0) | (imageBatch != NULL ? imageBatch->dstStages : 0);
    renderer->device->vkCmdPipelineBarrier(VKRenderer_Record(renderer), srcStages, dstStages,
                                           0, 0, NULL,
                                           bufferBatch != NULL ? bufferBatch->barrierCount : 0, bufferBarriers,
                                           imageBatch != NULL ? imageBatch->barrierCount : 0, imageBarriers);
}

/**
 * Validate the pipeline-independent parts of the renderer:
 * ensure the render pass is created and open with the correct composite, clip, stencil, transform.
 * Returns FALSE if the surface is not yet ready for drawing.
 */
VkBool32 VKRenderer_ValidateRenderPass() {
    assert(context.surface != NULL);
    VKSDOps* surface = context.surface;

    // Init render pass.
    if (surface->renderPass == NULL || !surface->renderPass->pendingCommands) {
        // We must only [re]init render pass between frames.
        // Be careful to NOT call VKRenderer_InitRenderPass between render passes within single frame.
        if (!VKRenderer_InitRenderPass(surface)) return VK_FALSE;
    }
    VKRenderPass* renderPass = surface->renderPass;

    // Validate render pass state.
    if (renderPass->state.composite != context.composite ||
        renderPass->clipModCount != context.clipModCount) {
        // ALPHA_COMPOSITE_DST keeps destination intact, so don't even bother to change the state.
        if (context.composite == ALPHA_COMPOSITE_DST) return VK_FALSE;
        // Check whether a logic composite is requested / supported.
        if (COMPOSITE_GROUP(context.composite) == LOGIC_COMPOSITE_GROUP &&
            (surface->device->caps & sun_java2d_vulkan_VKGPU_CAP_LOGIC_OP_BIT) == 0) {
            J2dTraceLn(J2D_TRACE_ERROR, "VKRenderer_ValidateRenderPass: logic composite not supported");
            return VK_FALSE;
        }
        VKCompositeMode oldComposite = renderPass->state.composite;
        VkBool32 clipChanged = renderPass->clipModCount != context.clipModCount;
        // Init stencil attachment, if needed.
        if (clipChanged && context.clipSpanVertices.size > 0 && surface->stencil == NULL) {
            if (surface->renderPass->pendingCommands) VKRenderer_FlushRenderPass(surface);
            if (!VKSD_ConfigureImageSurfaceStencil(surface)) return VK_FALSE;
        }
        // Update state.
        VKRenderer_FlushDraw(surface);
        renderPass->state.composite = context.composite;
        renderPass->clipModCount = context.clipModCount;
        // Begin render pass.
        VkBool32 renderPassJustStarted = !renderPass->pendingCommands;
        if (renderPassJustStarted) VKRenderer_BeginRenderPass(surface);
        // Validate current clip.
        if (clipChanged || renderPassJustStarted) {
            J2dTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_ValidateRenderPass: updating clip");
            surface->device->vkCmdSetScissor(renderPass->commandBuffer, 0, 1, &context.clipRect);
            if (clipChanged) {
                VKStencilMode stencilMode = STENCIL_MODE_NONE;
                if (context.clipSpanVertices.size > 0) {
                    VKRenderer_SetupStencil();
                    stencilMode = STENCIL_MODE_ON;
                } else if (surface->stencil != NULL) {
                    stencilMode = STENCIL_MODE_OFF;
                }
                // Reset the pipeline when changing stencil mode.
                if (renderPass->state.stencilMode != stencilMode) {
                    renderPass->state.shader = NO_SHADER;
                }
                renderPass->state.stencilMode = stencilMode;
            }
        }
        // Validate current composite.
        if (oldComposite != context.composite) {
            J2dTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_ValidateRenderPass: updating composite, old=%d, new=%d", oldComposite, context.composite);
            // Reset the pipeline.
            renderPass->state.shader = NO_SHADER;
        }
    }

    // Validate current transform.
    VKRenderer_ValidateTransform();

    return VK_TRUE;
}

/**
 * Setup pipeline for drawing. Returns FALSE if the surface is not yet ready for drawing.
 */
VkBool32 VKRenderer_Validate(VKShader shader, VKShaderVariant shaderVariant, VkPrimitiveTopology topology, AlphaType inAlphaType) {
    // If we are using the textureSource, flushing its render pass
    // can potentially reconfigure and flush the destination render pass (due to the dependency),
    // so we must do it before VKRenderer_ValidateRenderPass
    if ((shader & SHADER_ENUM_BASE_MASK) == SHADER_TEXTURE &&
        context.textureSource.surface != NULL &&
        context.textureSource.surface != context.surface) {
        VKRenderer_FlushRenderPass(context.textureSource.surface);
    }

    if (!VKRenderer_ValidateRenderPass()) return VK_FALSE;

    VKSDOps* surface = context.surface;
    assert(surface != NULL);
    VKRenderPass* renderPass = surface->renderPass;
    assert(renderPass != NULL && renderPass->pendingCommands); // guaranteed by VKRenderer_ValidateRenderPass

    // Validate current pipeline.
    if (renderPass->state.shader != shader ||
        renderPass->state.shaderVariant != shaderVariant ||
        renderPass->state.topology != topology ||
        renderPass->state.inAlphaType != inAlphaType) {
        J2dTraceLn(J2D_TRACE_VERBOSE, "VKRenderer_Validate: updating pipeline, old=%d, new=%d",
                   renderPass->state.shader, shader);
        VKRenderer_FlushDraw(surface);
        VkCommandBuffer cb = renderPass->commandBuffer;
        renderPass->state.shader = shader;
        renderPass->state.shaderVariant = shaderVariant;
        renderPass->state.topology = topology;
        renderPass->state.inAlphaType = inAlphaType;
        VKPipelineInfo pipelineInfo = VKPipelines_GetPipelineInfo(renderPass->context, renderPass->state);
        renderPass->pipelineInfo = pipelineInfo;
        surface->device->vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineInfo.pipeline);
        renderPass->vertexBufferWriting.bound = VK_FALSE;
        renderPass->maskFillBufferWriting.bound = VK_FALSE;

        // Always revalidate texturePaint on pipeline change
        // because its descriptor set might have been disturbed
        renderPass->textureSourceModCount = 0;

        // If pipeline uses mask fill layout, but the shader is not actually a MASK one, that must be a generic-layout pipeline.
        // In that case, we need to bind a mask buffer, even if we won't ever use it.
        // We could use VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT or nullDescriptor, but those require
        // optional features or extensions, so don't bother for now...
        // TODO this is ugly, do something with it.
        if ((pipelineInfo.layout == surface->device->renderer->pipelineContext->maskFillPipelineLayout ||
            pipelineInfo.layout == surface->device->renderer->pipelineContext->texturePipelineLayout) &&
            VKShader_GetCoverageSource(shader) != SHADER_COVERAGE_MASK) {
            VKRenderer_AllocateMaskFillBytes(0);
        }
    }

    VKRenderer_ValidateConstants();
    if (!VKRenderer_ValidateTextureSource()) return VK_FALSE;

    return VK_TRUE;
}

static VkBool32 VKRenderer_ValidatePaint(VKShaderCoverageSource shaderCoverageSource, VkPrimitiveTopology primitiveTopology) {
    return VKRenderer_Validate(context.shader | (shaderCoverageSource << SHADER_COVERAGE_ENUM_OFFSET), context.shaderVariant, primitiveTopology, context.inAlphaType);
}

// Drawing operations.

// Returns VK_TRUE when there is a non-empty hole.
static VkBool32 VKRenderer_MakeParallelogramRing(VKParallelogramRing* outRing,
                                                 VkBool32 fill,
                                                 jfloat x11, jfloat y11,
                                                 jfloat dx21, jfloat dy21,
                                                 jfloat dx12, jfloat dy12,
                                                 jfloat lwr21, jfloat lwr12) {
    if (fill) {
        lwr21 = lwr12 = 0.0f;
    }
    bool hasInnerHole = !fill && lwr21 < 1.0f && lwr12 < 1.0f;

    // These are all zero in the fill case,
    // and centerline-to-outer/inner deltas in the !fill case.
    float lineDx21 = dx21 * lwr21;
    float lineDy21 = dy21 * lwr21;
    float lineDx12 = dx12 * lwr12;
    float lineDy12 = dy12 * lwr12;
    float centerToLineEdgeDx = 0.5f * (lineDx21 + lineDx12);
    float centerToLineEdgeDy = 0.5f * (lineDy21 + lineDy12);
    *outRing = (VKParallelogramRing) {
        .outerX11 = x11 - centerToLineEdgeDx,
        .outerY11 = y11 - centerToLineEdgeDy,
        .innerX11 = x11 + centerToLineEdgeDx,
        .innerY11 = y11 + centerToLineEdgeDy,
        .outerDx21 = dx21 + lineDx21,
        .outerDy21 = dy21 + lineDy21,
        .outerDx12 = dx12 + lineDx12,
        .outerDy12 = dy12 + lineDy12,
    };
    // Only set inner sides in case of a non-inverted hole.
    if (hasInnerHole) {
        outRing->innerDx21 = dx21 - lineDx21;
        outRing->innerDy21 = dy21 - lineDy21;
        outRing->innerDx12 = dx12 - lineDx12;
        outRing->innerDy12 = dy12 - lineDy12;
    }
    return hasInnerHole;
}

void VKRenderer_RenderRect(VkBool32 fill, jint x, jint y, jint w, jint h) {
    if (fill) {
        if (w <= 0 || h <= 0) return;
        VKRenderer_RenderParallelogram(VK_TRUE, (float) x, (float) y, (float) w, 0, 0,(float) h, 0.0f, 0.0f);
        return;
    }

    if (w < 0 || h < 0) return;

    if (w <= 1 || h <= 1) {
        // No hole inside
        VKRenderer_RenderParallelogram(VK_TRUE, (float) x, (float) y, (float) w + 1.0f, 0, 0,(float) h + 1.0f, 0.0f, 0.0f);
    } else {
        VKRenderer_RenderParallelogram(VK_FALSE, (float) x + 0.5f, (float) y + 0.5f,
                                       (float) w, 0, 0,(float) h, 1.0f / (float) w, 1.0f / (float) h);
    }
}

void VKRenderer_RenderParallelogram(VkBool32 fill,
                                    jfloat x11, jfloat y11,
                                    jfloat dx21, jfloat dy21,
                                    jfloat dx12, jfloat dy12,
                                    jfloat lwr21, jfloat lwr12) {
    assert(lwr21 >= 0.0f && lwr12 >= 0.0f);
    if (dx21 * dy12 - dx12 * dy21 == 0.0f) return; // Ignore degenerate parallelograms
    if (!VKRenderer_ValidatePaint(SHADER_COVERAGE_NONE, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST)) return; // Not ready.

    VKParallelogramRing ring;
    VkBool32 hasInnerHole = VKRenderer_MakeParallelogramRing(&ring, fill, x11, y11, dx21, dy21, dx12, dy12, lwr21, lwr12);

    VKVertex outerVertices[4] = {
        { .x = ring.outerX11, .y = ring.outerY11, .data = context.vertexData },
        { .x = ring.outerX11 + ring.outerDx21, .y = ring.outerY11 + ring.outerDy21, .data = context.vertexData },
        { .x = ring.outerX11 + ring.outerDx21 + ring.outerDx12, .y = ring.outerY11 + ring.outerDy21 + ring.outerDy12, .data = context.vertexData },
        { .x = ring.outerX11 + ring.outerDx12, .y = ring.outerY11 + ring.outerDy12, .data = context.vertexData },
    };

    VKVertex* vs;
    VK_DRAW(vs, 1, hasInnerHole ? 24 : 6); // 8 triangles with hole / 2 triangles with no hole
    uint32_t i = 0;
    if (hasInnerHole) {
        VKVertex innerVertices[4] = {
            { .x = ring.innerX11, .y = ring.innerY11, .data = context.vertexData },
            { .x = ring.innerX11 + ring.innerDx21, .y = ring.innerY11 + ring.innerDy21, .data = context.vertexData },
            { .x = ring.innerX11 + ring.innerDx21 + ring.innerDx12, .y = ring.innerY11 + ring.innerDy21 + ring.innerDy12, .data = context.vertexData },
            { .x = ring.innerX11 + ring.innerDx12, .y = ring.innerY11 + ring.innerDy12, .data = context.vertexData },
        };
        for (uint32_t corner = 0; corner < 4; ++corner) {
            uint32_t nextCorner = (corner + 1) % 4;
            vs[i++] = outerVertices[corner]; vs[i++] = outerVertices[nextCorner]; vs[i++] = innerVertices[corner];
            vs[i++] = innerVertices[corner]; vs[i++] = outerVertices[nextCorner]; vs[i++] = innerVertices[nextCorner];
        }
    } else {
        vs[i++] = outerVertices[0]; vs[i++] = outerVertices[1]; vs[i++] = outerVertices[2];
        vs[i++] = outerVertices[3]; vs[i++] = outerVertices[0]; vs[i++] = outerVertices[2];
    }
}

void VKRenderer_RenderAAParallelogram(VkBool32 fill,
                                      jfloat x11, jfloat y11,
                                      jfloat dx21, jfloat dy21,
                                      jfloat dx12, jfloat dy12,
                                      jfloat lwr21, jfloat lwr12) {
    assert(lwr21 >= 0.0f && lwr12 >= 0.0f);
    if (dx21 * dy12 - dx12 * dy21 == 0.0f) return; // Ignore degenerate parallelograms
    if (!VKRenderer_ValidatePaint(SHADER_COVERAGE_AA_PARALLELOGRAM, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP)) return;

    VKParallelogramRingInstance* inst;
    VK_DRAW_INSTANCES(inst, 1, 10);
    VKRenderer_MakeParallelogramRing(&inst->ring, fill, x11, y11, dx21, dy21, dx12, dy12, lwr21, lwr12);
    inst->data = context.vertexData;
}

static void VKRenderer_SetVKVerticesToCornersOfInclusiveIntRect(
    jint x1, jint y1, jint x2, jint y2,
    VKVertex* p1, VKVertex* p2, VKVertex* p3, VKVertex* p4) {

    assert(x1 <= x2 && y1 <= y2);

    p1->x = p4->x = (float) x1;
    p2->x = p3->x = (float) (x2 + 1);
    p1->y = p2->y = (float) y1;
    p3->y = p4->y = (float) (y2 + 1);
}

void VKRenderer_DrawLine(jint x1, jint y1, jint x2, jint y2) {
    if (!VKRenderer_ValidatePaint(SHADER_COVERAGE_NONE, VK_PRIMITIVE_TOPOLOGY_LINE_LIST)) return;

    VKVertex* vs;
    VK_DRAW(vs, 1, 2);
    vs[0].data = vs[1].data = context.vertexData;

    // DrawLine implementation same as in OGLRenderer.c
    if (y1 == y2) {
        // horizontal
        float fx1 = (float)x1;
        float fx2 = (float)x2;
        float fy  = ((float)y1) + 0.2f;

        if (x1 > x2) {
            float t = fx1; fx1 = fx2; fx2 = t;
        }

        vs[0].x = fx1 + 0.2f;
        vs[0].y = fy;
        vs[1].x = fx2 + 1.2f;
        vs[1].y = fy;
    } else if (x1 == x2) {
        // vertical
        float fx  = ((float)x1) + 0.2f;
        float fy1 = (float)y1;
        float fy2 = (float)y2;

        if (y1 > y2) {
            float t = fy1; fy1 = fy2; fy2 = t;
        }

        vs[0].x = fx;
        vs[0].y = fy1 + 0.2f;
        vs[1].x = fx;
        vs[1].y = fy2 + 1.2f;
    } else {
        // diagonal
        float fx1 = (float)x1;
        float fy1 = (float)y1;
        float fx2 = (float)x2;
        float fy2 = (float)y2;

        if (x1 < x2) {
            fx1 += 0.2f;
            fx2 += 1.0f;
        } else {
            fx1 += 0.8f;
            fx2 -= 0.2f;
        }

        if (y1 < y2) {
            fy1 += 0.2f;
            fy2 += 1.0f;
        } else {
            fy1 += 0.8f;
            fy2 -= 0.2f;
        }
        vs[0].x = fx1;
        vs[0].y = fy1;
        vs[1].x = fx2;
        vs[1].y = fy2;
    }
}

void VKRenderer_DrawPoly(jint nPoints, jint isClosed,
                         jint transX, jint transY,
                         jint *xPoints, jint *yPoints) {
    // Impl copied from OGLRenderer with minor modifications

    // Note that BufferedRenderPipe.drawPoly() has already rejected polys
    // with nPoints<2, so we can be certain here that we have nPoints>=2.
    assert(xPoints != NULL && yPoints != NULL && nPoints >= 2);

    if (!VKRenderer_ValidatePaint(SHADER_COVERAGE_NONE, VK_PRIMITIVE_TOPOLOGY_LINE_LIST)) return;

    jint mx = xPoints[0];
    jint my = yPoints[0];
    bool isEmpty = true;

    VKVertex p1 = { .data = context.vertexData };
    VKVertex p2 = { .x = (float) (mx + transX) + 0.5f, .y = (float) (my + transY) + 0.5f, .data = context.vertexData };
    VKVertex* vs;

    for (jint i = 1; i < nPoints; i++) {
        jint x = xPoints[i];
        jint y = yPoints[i];

        isEmpty = isEmpty && (x == mx && y == my);

        // Translate each vertex by a fraction so that we hit pixel centers.
        p1 = p2;
        p2.x = (float) (xPoints[i] + transX) + 0.5f;
        p2.y = (float) (yPoints[i] + transY) + 0.5f;
        VK_DRAW(vs, 1, 2);
        vs[0] = p1; vs[1] = p2;
    }

    if (isClosed && !isEmpty &&
        (xPoints[nPoints-1] != mx ||
         yPoints[nPoints-1] != my))
    {
        // In this case, the polyline's start and end positions are
        // different and need to be closed manually; we do this by adding
        // one more segment back to the starting position.  Note that we
        // do not need to fill in the last pixel (as we do in the following
        // block) because we are returning to the starting pixel, which
        // has already been filled in.
        p1 = p2;
        p2.x = (float) (mx + transX) + 0.5f;
        p2.y = (float) (my + transY) + 0.5f;
        VK_DRAW(vs, 1, 2);
        vs[0] = p1; vs[1] = p2;
    } else if (!isClosed || isEmpty) {
        // OpenGL omits the last pixel in a polyline, so we fix this by
        // adding a one-pixel segment at the end.  Also, if the polyline
        // never went anywhere (isEmpty is true), we need to use this
        // workaround to ensure that a single pixel is touched.
        mx = xPoints[nPoints-1] + transX;
        my = yPoints[nPoints-1] + transY;
        p1.x = (float) mx;
        p1.y = (float) my;
        p2.x = (float) (mx + 1);
        p2.y = (float) (my + 1);
        VK_DRAW(vs, 1, 2);
        vs[0] = p1; vs[1] = p2;
    }
}

void VKRenderer_DrawPixel(jint x, jint y) {
    if (!VKRenderer_ValidatePaint(SHADER_COVERAGE_NONE, VK_PRIMITIVE_TOPOLOGY_LINE_LIST)) return;

    VKVertex *vs;
    VK_DRAW(vs, 1, 2);
    vs[0] = (VKVertex) { .x = (float) x, .y = (float) y, .data = context.vertexData };
    vs[1] = (VKVertex) { .x = (float) (x + 1), .y = (float) (y + 1), .data = context.vertexData };
}

void VKRenderer_DrawScanlines(jint count, jint* scanlines) {
    if (count == 0) return;
    if (!VKRenderer_ValidatePaint(SHADER_COVERAGE_NONE, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST)) return;

    VKVertex p1 = { .data = context.vertexData };
    VKVertex p2 = { .data = context.vertexData };
    VKVertex p3 = { .data = context.vertexData };
    VKVertex p4 = { .data = context.vertexData };

    VKVertex* vs;
    for (uint32_t primitivesDrawn = 0; primitivesDrawn < (uint32_t) count;) {
        uint32_t currentDraw = VK_DRAW(vs, (uint32_t) count - primitivesDrawn, 6);
        for (uint32_t i = 0; i < currentDraw; ++i) {
            jint x1 = *(scanlines++);
            jint x2 = *(scanlines++);
            jint y = *(scanlines++);
            VKRenderer_SetVKVerticesToCornersOfInclusiveIntRect(
                x1, y, x2, y, &p1, &p2, &p3, &p4);

            vs[0] = p1; vs[1] = p2; vs[2] = p3; vs[3] = p3; vs[4] = p4; vs[5] = p1;
            vs += 6;
        }
        primitivesDrawn += currentDraw;
    }
}

void VKRenderer_FillSpans(jint spanCount, jint *spans) {
    if (spanCount == 0) return;
    if (!VKRenderer_ValidatePaint(SHADER_COVERAGE_NONE, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST)) return; // Not ready.

    jfloat x1 = (float)*(spans++);
    jfloat y1 = (float)*(spans++);
    jfloat x2 = (float)*(spans++);
    jfloat y2 = (float)*(spans++);
    VKVertex p1 = {x1, y1, context.vertexData};
    VKVertex p2 = {x2, y1, context.vertexData};
    VKVertex p3 = {x2, y2, context.vertexData};
    VKVertex p4 = {x1, y2, context.vertexData};

    VKVertex* vs;
    VK_DRAW(vs, 1, 6);
    vs[0] = p1; vs[1] = p2; vs[2] = p3; vs[3] = p3; vs[4] = p4; vs[5] = p1;

    for (int i = 1; i < spanCount; i++) {
        p1.x = p4.x = (float)*(spans++);
        p1.y = p2.y = (float)*(spans++);
        p2.x = p3.x = (float)*(spans++);
        p3.y = p4.y = (float)*(spans++);

        VK_DRAW(vs, 1, 6);
        vs[0] = p1; vs[1] = p2; vs[2] = p3; vs[3] = p3; vs[4] = p4; vs[5] = p1;
    }
}

void VKRenderer_MaskFill(jint x, jint y, jint w, jint h,
                         jint maskoff, jint maskscan, jint masklen, const uint8_t *mask) {
    if (!VKRenderer_ValidatePaint(SHADER_COVERAGE_MASK, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST)) return; // Not ready.

    // maskoff is the offset from the beginning of mask,
    // it's the same as x and y offset within a tile (maskoff % maskscan, maskoff / maskscan).
    // maskscan is the number of bytes in a row/
    // masklen is the size of the whole mask tile, it may be way bigger, than number of actually needed bytes.
    uint32_t byteCount = maskscan * h;
    if (mask == NULL) {
        maskscan = 0;
        byteCount = 1;
    }
    BufferWritingState maskState = VKRenderer_AllocateMaskFillBytes(byteCount);
    if (mask != NULL) {
        memcpy(maskState.data, mask + maskoff, byteCount);
    } else {
        // Special case, fully opaque mask
        *((char *)maskState.data) = (char)0xFF;
    }

    VKMaskFillVertex* vs;
    VK_DRAW(vs, 1, 6);
    int offset = (int) maskState.offset;
    VKMaskFillVertex p1 = {x, y, offset, maskscan, context.vertexData};
    VKMaskFillVertex p2 = {x + w, y, offset, maskscan, context.vertexData};
    VKMaskFillVertex p3 = {x + w, y + h, offset, maskscan, context.vertexData};
    VKMaskFillVertex p4 = {x, y + h, offset, maskscan, context.vertexData};
    // Always keep p1 as provoking vertex for correct origin calculation in vertex shader.
    vs[0] = p1; vs[1] = p3; vs[2] = p2;
    vs[3] = p1; vs[4] = p3; vs[5] = p4;
}

void VKRenderer_BlitFromTemporaryTextureSource(VKTextureSource textureSource, AlphaType textureAlphaType,
                                               float sx1, float sy1, float sx2, float sy2,
                                               float dx1, float dy1, float dx2, float dy2) {
    VKShaderConstants previousShaderConstants = context.constants.shader;

    VKTransform deviceToUserTransform = context.constants.transform; // at this point, it's actually user -> device
    if (!VKUtil_InvertTransform(&deviceToUserTransform)) return; // now it's device -> user

    // texturePaint := user -> sourceTexel
    // If this fails, texturePaint is unmodified.
    if (!VKUtil_MakeRectToRectTransform(dx1, dy1, dx2, dy2,
                                        sx1, sy1, sx2, sy2,
                                        &context.constants.shader.texturePaint)) return;

    // texturePaint := (user -> sourceTexel) * (device -> user) = device -> sourceTexel
    VKUtil_ConcatenateTransform(&context.constants.shader.texturePaint, &deviceToUserTransform);
    ++context.constantsModCount;

    VKShader previousShader = context.shader;
    VKShaderVariant previousShaderVariant = context.shaderVariant;
    AlphaType previousAlphaType = context.inAlphaType;
    VKTextureSource previousTextureSource = context.textureSource;

    context.shader = SHADER_TEXTURE;
    context.shaderVariant = NO_SHADER_VARIANT;
    context.inAlphaType = textureAlphaType;
    context.textureSource = textureSource;
    ++context.textureSourceModCount;

    VKRenderer_RenderParallelogram(VK_TRUE, dx1, dy1, dx2 - dx1, 0.0f, 0.0f, dy2 - dy1, /* unused */ 0.0f, /* unused */ 0.0f);

    context.constants.shader = previousShaderConstants;
    ++context.constantsModCount;
    context.shader = previousShader;
    context.shaderVariant = previousShaderVariant;
    context.inAlphaType = previousAlphaType;
    context.textureSource = previousTextureSource;
    ++context.textureSourceModCount;
}

void VKRenderer_SetLinearGradientPaint(jboolean linear, jint cycleMethod,
                                       jint numStops, float p0,
                                       float p1, float p3, void* fractions, void* pixels)
{
    assert(numStops <= MULTI_MAX_FRACTIONS_VK_LINEAR);


    context.inAlphaType = ALPHA_TYPE_PRE_MULTIPLIED;
    context.shaderVariant = cycleMethod | (linear << 2);
    context.shader = SHADER_GRADIENT_LINEAR_PUSH;
    VKLinearGradientPaintConstants* constants = &context.constants.shader.linearGradientPaint;
    *constants = (VKLinearGradientPaintConstants) {
        .p0 = p0, .p1 = p1, .p3 = p3
    };
    memcpy(constants->fractions, fractions, numStops * sizeof(float));
    memcpy(constants->sRGBPackedColors, pixels, numStops * sizeof(uint32_t));
    context.constantsModCount++;
}

void VKRenderer_SetRadialGradientPaint(jboolean linear, jint cycleMethod, jint numStops, float m00,
    float m01, float m02, float m10, float m11, float m12, float focusX, void* fractions, void* pixels)
{
    assert(numStops <= MULTI_MAX_FRACTIONS_VK_RADIAL);

    context.inAlphaType = ALPHA_TYPE_PRE_MULTIPLIED;
    context.shaderVariant = cycleMethod | (linear << 2);
    context.shader = SHADER_GRADIENT_RADIAL_PUSH;
    VKRadialGradientPaintConstants* constants = &context.constants.shader.radialGradientPaint;
    *constants = (VKRadialGradientPaintConstants) {
        .m00 = m00, .m01 = m01, .m02 = m02,
        .m10 = m10, .m11 = m11, .m12 = m12,
        .precalc_x = focusX,
        .precalc_y = 1.0f - focusX * focusX
    };
    constants->precalc_z = 1.0f / constants->precalc_y;
    memcpy(constants->fractions, fractions, numStops * sizeof(float));
    memcpy(constants->sRGBPackedColors, pixels, numStops * sizeof(uint32_t));
    context.constantsModCount++;
}

void VKRenderer_SetTexturePaint(jboolean filter, VKSDOps* pSrc,
                                jdouble xp0, jdouble xp1, jdouble xp3,
                                jdouble yp0, jdouble yp1, jdouble yp3) {
    if (pSrc == NULL) {
        J2dRlsTraceLn(J2D_TRACE_ERROR, "VKRenderer_SetTexturePaint: pSrc is null");
        return;
    }

    context.inAlphaType = VKSD_GetSamplingInAlphaType(pSrc);

    context.textureSource = (VKTextureSource) {
        .surface = pSrc,
        .filter = filter
                  ? java_awt_image_AffineTransformOp_TYPE_BILINEAR
                  : java_awt_image_AffineTransformOp_TYPE_NEAREST_NEIGHBOR,
        .addressing = SAMPLER_ADDRESSING_REPEAT_NORMALIZED
    };
    ++context.textureSourceModCount;

    context.shader = SHADER_TEXTURE;
    context.shaderVariant = NO_SHADER_VARIANT;
    context.constants.shader.texturePaint = (VKTransform) {
        .m00 = (float) xp0, .m01 = (float) xp1, .m02 = (float) xp3,
        .m10 = (float) yp0, .m11 = (float) yp1, .m12 = (float) yp3
    };
    ++context.constantsModCount;
}

void VKRenderer_ResetTextureSource() {
    if (context.textureSource.surface != NULL || context.textureSource.image != NULL) {
        context.textureSource = (VKTextureSource) {0};
        ++context.textureSourceModCount;
    }
}

void VKRenderer_ResetPaint() {
    VKRenderer_ResetTextureSource();
}

void VKRenderer_AddSurfaceDependency(VKSDOps* src, VKSDOps* dst) {
    assert(src != NULL);
    assert(dst != NULL);
    assert(dst->renderPass != NULL);
    // We don't care much about duplicates in our dependency arrays,
    // so just make a lazy deduplication attempt by checking the last element.
    if (src->dependentSurfaces.size == 0 || ARRAY_LAST(src->dependentSurfaces) != dst) {
        ARRAY_PUSH_BACK(src->dependentSurfaces) = dst;
    }
    if (dst->renderPass->usedSurfaces.size == 0 || ARRAY_LAST(dst->renderPass->usedSurfaces) != src) {
        ARRAY_PUSH_BACK(dst->renderPass->usedSurfaces) = src;
    }
}

void VKRenderer_DrawGlyphList(jint numGlyphs,
    jfloat glyphListOrigX, jfloat glyphListOrigY,
    jboolean usePositions, unsigned char* images, unsigned char* positions) {

    J2dRlsTraceLn(J2D_TRACE_VERBOSE,
                  "VKRenderQueue_flushBuffer: DRAW_GLYPH_LIST");
    // TODO this is a quick and dirty implementation of greyscale-AA text rendering over MASK_FILL. Need to do better.
    jfloat glyphx, glyphy;
    for (int i = 0; i < numGlyphs; i++) {
        GlyphInfo* ginfo = jlong_to_ptr(NEXT_LONG(images));
        if (usePositions) {
            jfloat posx = NEXT_FLOAT(positions);
            jfloat posy = NEXT_FLOAT(positions);
            glyphx = glyphListOrigX + posx + ginfo->topLeftX;
            glyphy = glyphListOrigY + posy + ginfo->topLeftY;
        } else {
            glyphx = glyphListOrigX + ginfo->topLeftX;
            glyphy = glyphListOrigY + ginfo->topLeftY;
            glyphListOrigX += ginfo->advanceX;
            glyphListOrigY += ginfo->advanceY;
        }

        if (ginfo->format != sun_font_StrikeCache_PIXEL_FORMAT_GREYSCALE &&
            ginfo->format != sun_font_StrikeCache_PIXEL_FORMAT_BGRA)
            continue;

        if (ginfo->height * ginfo->rowBytes == 0) continue;

        // Calculate subpixel offset.
        int rx = ginfo->subpixelResolutionX, ry = ginfo->subpixelResolutionY;
        int x = floor(glyphx), y = floor(glyphy);
        int xOffset, yOffset;
        if ((rx == 1 && ry == 1) || rx <= 0 || ry <= 0) {
            xOffset = yOffset = 0;
        } else {
            xOffset = (int)((glyphx - (float)x) * (float)rx);
            yOffset = (int)((glyphy - (float)y) * (float)ry);
        }

        const unsigned char* image = ginfo->image + (ginfo->rowBytes * ginfo->height) * (
                xOffset + yOffset * rx);
        if (ginfo->format == sun_font_StrikeCache_PIXEL_FORMAT_BGRA) {
            VKBlitLoops_DrawColorGlyph(x, y, ginfo->width, ginfo->height,
                                       ginfo->rowBytes, image);
            continue;
        }

        VKRenderer_MaskFill(x, y,
                            ginfo->width, ginfo->height,
                            0, ginfo->rowBytes,
                            ginfo->height * ginfo->rowBytes,
                            image);
    }
}

/*
 * Class:     sun_java2d_vulkan_VKTextRenderer
 * Method:    drawGlyphList
 * Signature: (IZZZIFF[J[F)V
 */
JNIEXPORT void JNICALL
Java_sun_java2d_vulkan_VKTextRenderer_drawGlyphList
    (JNIEnv *env, jobject self,
     jint totalGlyphs,
     jboolean usePositions,
     jboolean subPixPos,
     jboolean rgbOrder,
     jint lcdContrast,
     jfloat glyphListOrigX,
     jfloat glyphListOrigY,
     jlongArray glyphImages,
     jfloatArray glyphPositions)
{
    unsigned char *images = NULL;

    J2dTraceLn(J2D_TRACE_INFO, "VKTextRenderer_drawGlyphList");

    images = (unsigned char *)(*env)->GetPrimitiveArrayCritical(env, glyphImages, NULL);
    if (images != NULL) {
        if (usePositions) {
            unsigned char *positions =
                (*env)->GetPrimitiveArrayCritical(env, glyphPositions, NULL);
            if (positions != NULL) {
                VKRenderer_DrawGlyphList(totalGlyphs,
                                         glyphListOrigX,
                                         glyphListOrigY,
                                         usePositions,
                                         images,
                                         positions);
                (*env)->ReleasePrimitiveArrayCritical(env, glyphPositions, positions, JNI_ABORT);
            }
        } else {
            VKRenderer_DrawGlyphList(totalGlyphs,
                                         glyphListOrigX,
                                         glyphListOrigY,
                                         usePositions,
                                         images, NULL);
        }
        (*env)->ReleasePrimitiveArrayCritical(env, glyphImages, images, JNI_ABORT);
    }
}
