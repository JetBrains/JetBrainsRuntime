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

package sun.java2d.vulkan;

import sun.util.logging.PlatformLogger;

import java.awt.Toolkit;
import java.security.AccessController;
import java.security.PrivilegedAction;
import java.util.Arrays;
import java.util.function.Supplier;
import java.util.stream.Stream;

public final class VKEnv {

    private static final PlatformLogger log = PlatformLogger.getLogger("sun.java2d.vulkan.VKEnv");

    private static final class Options {

        @SuppressWarnings("removal")
        private static final String vulkanProperty = AccessController.doPrivileged(
                (PrivilegedAction<String>) () -> System.getProperty("sun.java2d.vulkan", ""));

        private static final boolean forceVulkan = "force".equalsIgnoreCase(vulkanProperty);
        private static final boolean vulkan = forceVulkan || "true".equalsIgnoreCase(vulkanProperty);
        private static final boolean verbose = "True".equals(vulkanProperty) || "Force".equals(vulkanProperty);
        private static final boolean enableUnsupportedDevices = "true".equalsIgnoreCase(System.getProperty("sun.java2d.vulkan.enableUnsupportedDevices", ""));

        @SuppressWarnings("removal")
        private static final boolean accelsd = vulkan && "true".equalsIgnoreCase(AccessController.doPrivileged(
                (PrivilegedAction<String>) () -> System.getProperty("sun.java2d.vulkan.accelsd", "true")));

        @SuppressWarnings("removal")
        private static final int deviceNumber = !vulkan ? 0 : AccessController.doPrivileged(
                (PrivilegedAction<Integer>) () -> Integer.getInteger("sun.java2d.vulkan.deviceNumber", -1));
    }

    private static final int UNINITIALIZED = 0;
    private static final int DISABLED      = 1;
    private static final int ENABLED       = 2;
    private static final int ACCELSD_BIT   = 4;
    private static final int PRESENT_BIT   = 8;

    private static volatile int state = UNINITIALIZED;
    private static VKGPU[] devices;
    private static VKGPU defaultDevice;

    public static native long initPlatformWayland();
    public static native long initPlatformX11(long nativePtr);
    public static native long initPlatformWin32();
    private static native VKGPU[] initNative(long platformData);

    static class VKInitializationException extends RuntimeException {
        private static final long serialVersionUID = 7476713504086007145L;
        public VKInitializationException(String message) {
            super(message);
        }
    }

    // for use in init's getPlatformData
    public static void requireForceVulkan(String platformDescription) {
        if (Options.forceVulkan) {
            return;
        }
        throw new VKInitializationException("Vulkan is experimental on '" + platformDescription + "', use -Dsun.java2d.vulkan=Force to enable anyway.");
    }

    // for use in init's getPlatformData: a pipeline that started and takes precedence over Vulkan
    public static void requireNotSuperseded(String pipeline, boolean pipelineStarted) {
        if (pipelineStarted) {
            throw new VKInitializationException("the " + pipeline + " pipeline started and takes precedence over Vulkan");
        }
    }

    public static synchronized void init(Supplier<Long> getPlatformData) {
        if (state != UNINITIALIZED) return;
        int newState = DISABLED;
        if (Options.vulkan) {
            try {
                devices = initNative(getPlatformData.get());
                if (devices == null) {
                    throw new VKInitializationException("Vulkan initialization failed, run with J2D_TRACE_LEVEL=2 for details.");
                }
                if (!Options.enableUnsupportedDevices) {
                    // Remove unsupported devices from the device list.
                    devices = Arrays.stream(devices).filter(device -> {
                        VKGPU.Type type = device.getType();
                        // Only HW devices are supported.
                        return type == VKGPU.Type.DISCRETE_GPU || type == VKGPU.Type.INTEGRATED_GPU;
                    }).toArray(VKGPU[]::new);
                    if (devices.length == 0) {
                        devices = null;
                        throw new VKInitializationException("No supported Vulkan devices found, disabling Vulkan. " +
                                "Provide -Dsun.java2d.vulkan.enableUnsupportedDevices=true to show unsupported devices (only use this for testing!).");
                    }
                }
                newState = ENABLED;
                if (Options.accelsd) newState |= ACCELSD_BIT;

                if (Options.deviceNumber >= 0 && Options.deviceNumber < devices.length) {
                    defaultDevice = devices[Options.deviceNumber];
                } else {
                    if (Options.deviceNumber != -1 && log.isLoggable(PlatformLogger.Level.WARNING)) {
                        log.warning("Invalid deviceNumber provided: " + Options.deviceNumber + ", using auto-selection instead.");
                    }
                    // Try to pick the first presentable device.
                    // If none, pick the first device.
                    defaultDevice = Arrays.stream(devices).filter(VKGPU::isPresentable).findFirst().orElse(devices[0]);
                }
                // Check whether presentation is supported.
                // Only use the default device's present bit, otherwise windows would silently use another device.
                if (defaultDevice.isPresentable()) {
                    newState |= PRESENT_BIT;
                }

                VKBlitLoops.register();
                VKMaskFill.register();
                VKMaskBlit.register();
            } catch (UnsatisfiedLinkError | VKInitializationException e) {
                newState = DISABLED;
                if (Options.verbose) {
                    System.err.println("Vulkan backend is not available");
                    e.printStackTrace(System.err);
                }
                if (log.isLoggable(PlatformLogger.Level.WARNING)) {
                    log.warning("Vulkan backend is not available", e);
                }
            }
        }
        state = newState;

        if (Options.verbose || log.isLoggable(PlatformLogger.Level.FINE)) {
            StringBuilder msg = new StringBuilder("Vulkan rendering enabled: ");
            if (isVulkanEnabled()) {
                msg.append("YES")
                        .append("\n  Presentation enabled: ").append(isPresentationEnabled() ? "YES" : "NO")
                        .append("\n  Accelerated surface data enabled: ").append(isSurfaceDataAccelerated() ? "YES" : "NO")
                        .append("\n  Devices:");
                for (int i = 0; i < devices.length; i++) {
                    VKGPU d = devices[i];
                    msg.append(d == defaultDevice ? "\n    *" : "\n     ").append(i).append(": ").append(d.getName());
                }
            } else {
                msg.append("NO");
            }
            String message = msg.toString();
            if (Options.verbose) {
                System.err.println(message);
            }
            if (log.isLoggable(PlatformLogger.Level.FINE)) {
                log.fine(message);
            }
        }
    }

    private static void checkInit() {
        if (state != UNINITIALIZED) return;
        // No platform data is needed when Options.vulkan is false.
        // We should not take the VKEnv monitor here because it would lead to a lock order inversion
        // between Toolkit.class and VKEnv.class,
        // which leads to a potential deadlock on a **concurrent** toolkit initialization triggered outside of checkInit.
        if (Options.vulkan) {
            // Try initializing the Toolkit first to give it a chance to init Vulkan with proper platform data.
            Toolkit.getDefaultToolkit();
        }
        // Still not initialized? Init without platform data.
        if (state == UNINITIALIZED) init(() -> 0L);
    }

    public static boolean isVulkanEnabled() {
        checkInit();
        return (state & ENABLED) == ENABLED;
    }

    public static boolean isPresentationEnabled() {
        checkInit();
        return (state & PRESENT_BIT) != 0;
    }

    public static boolean isSurfaceDataAccelerated() {
        checkInit();
        return (state & ACCELSD_BIT) != 0;
    }

    public static Stream<VKGPU> getDevices() {
        checkInit();
        final VKGPU first = defaultDevice;
        return Stream.concat(Stream.of(first), Stream.of(devices).filter(d -> d != first));
    }

    public static Boolean resolveTrueFalseAutoProperty(String propertyName, String propertyStr) {
        if (propertyStr.equalsIgnoreCase("true")) {
            return true;
        }
        if (propertyStr.equalsIgnoreCase("false")) {
            return false;
        }
        if (!propertyStr.equalsIgnoreCase("auto")) {
            if (log.isLoggable(PlatformLogger.Level.WARNING)) {
                log.warning(String.format("Property %s must be one of true|false|auto, but '%s' provided instead - treating as 'auto'.", propertyName, propertyStr));
            }
        }
        return null;
    }
}
