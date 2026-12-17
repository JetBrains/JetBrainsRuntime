/*
 * Copyright 2024-2026 JetBrains s.r.o.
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

import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jtreg.SkippedException;
import sun.awt.image.SurfaceManager;
import sun.java2d.Disposer;
import sun.java2d.DisposerRecord;
import sun.java2d.SurfaceData;
import sun.java2d.vulkan.VKEnv;
import sun.java2d.vulkan.VKGraphicsConfig;
import sun.java2d.vulkan.VKSurfaceData;

import java.awt.Graphics2D;
import java.awt.image.VolatileImage;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

abstract class VulkanDisposeTest {

    static final int SKIPPED_EXIT_CODE = 2;

    private static final int FILL_BYTE = 0xec;

    private static final int MAX_GC_ITERATIONS = 1000;

    protected VolatileImage a;

    protected VolatileImage b;

    /** Strong reference: java.util.logging keeps loggers weakly, and the
     * handler must survive until init is done.
     */
    private static final Logger VKENV_LOG = Logger.getLogger("sun.java2d.vulkan.VKEnv");
    private static volatile Throwable vulkanInitFailure;

    /**
     * Returns {@code true} if Vulkan is enabled.
     * Returns {@code false} if Vulkan was disabled because no supported
     * (hardware) device was found, e.g. the system has only llvmpipe: VKEnv
     * then throws VKInitializationException, logs it and disables Vulkan.
     * This is the expected outcome on such systems. Any other reason for
     * Vulkan being disabled fails the test.
     */
    private static boolean checkVulkanEnabled() {
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getThrown() != null) vulkanInitFailure = record.getThrown();
            }
            @Override
            public void flush() {}
            @Override
            public void close() {}
        };
        VKENV_LOG.addHandler(handler);
        try {
            if (VKEnv.isVulkanEnabled()) return true;
        } finally {
            VKENV_LOG.removeHandler(handler);
        }
        Throwable failure = vulkanInitFailure;
        if (failure != null
                && failure.getClass().getName().equals("sun.java2d.vulkan.VKEnv$VKInitializationException")
                && String.valueOf(failure.getMessage()).startsWith("No supported Vulkan devices found")) {
            System.out.println("Vulkan is disabled because no supported device was found (expected, e.g. only llvmpipe): "
                    + failure.getMessage());
            return false;
        }
        throw new Error("Vulkan not enabled", failure);
    }

    protected VulkanDisposeTest() {
        try {
            if (!checkVulkanEnabled()) {
                // runInChildJVM turns this into a skip of the test.
                throw new SkippedException("no supported Vulkan device found");
            }
            VKGraphicsConfig gc =
                    VKEnv.getDevices().findFirst().get().getOffscreenGraphicsConfigs().findFirst().get();
            a = gc.createCompatibleVolatileImage(100, 100, VolatileImage.TRANSLUCENT, VKSurfaceData.RT_TEXTURE);
            b = gc.createCompatibleVolatileImage(100, 100, VolatileImage.TRANSLUCENT, VKSurfaceData.RT_TEXTURE);

            // Blit a onto b
            Graphics2D g = (Graphics2D) b.getGraphics();
            g.drawImage(a, 0, 0, null);
            g.dispose();

            test();
        } catch (SkippedException e) {
            // runInChildJVM turns this exit code back into a skip.
            System.out.println("Skipped: " + e.getMessage());
            System.exit(SKIPPED_EXIT_CODE);
        }
    }
    protected abstract void test();

    protected final void disposeSource() {
        WeakReference<SurfaceData> ref = surfaceDataRef(a);
        a = null;
        awaitDisposal(ref);
    }

    protected final void disposeDestination() {
        WeakReference<SurfaceData> ref = surfaceDataRef(b);
        b = null;
        awaitDisposal(ref);
    }

    private static WeakReference<SurfaceData> surfaceDataRef(VolatileImage image) {
        return new WeakReference<>(SurfaceManager.getManager(image).getPrimarySurfaceData());
    }

    private static void awaitDisposal(WeakReference<SurfaceData> ref)  {
        for (int i = 0; i < MAX_GC_ITERATIONS && ref.get() != null; i++) {
            System.gc();
        }
        if (ref.get() != null) {
            throw new SkippedException(
                    "SurfaceData was not collected after " + MAX_GC_ITERATIONS + " iterations");
        }

        // Make sure that we processed DISPOSE_SURFACE and freed the native VKSDOps
        CountDownLatch disposed = new CountDownLatch(1);
        Object marker = new Object();
        Disposer.addRecord(marker, (DisposerRecord) disposed::countDown);
        marker = null;
        try {
            for (int i = 0; i < MAX_GC_ITERATIONS && !disposed.await(1, TimeUnit.MILLISECONDS); i++) {
                System.gc();
            }
        }  catch (InterruptedException e) {
            throw new SkippedException("Java2D Disposer wait was interrupted");
        }
        if (disposed.getCount() != 0) {
            throw new SkippedException(
                    "Java2D Disposer did not run after " + MAX_GC_ITERATIONS + " iterations");
        }
    }

    static void runInChildJVM(String className) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                "--add-exports", "java.desktop/sun.java2d=ALL-UNNAMED",
                "--add-exports", "java.desktop/sun.java2d.vulkan=ALL-UNNAMED",
                "--add-exports", "java.desktop/sun.awt.image=ALL-UNNAMED",
                "-Djava.awt.headless=true",
                "-Dsun.java2d.vulkan=True",
                "-Dsun.java2d.vulkan.leOptimizations=true"));
        command.add(className);
        command.add("child");

        ProcessBuilder pb = ProcessTools.createTestJavaProcessBuilder(command);
        // Disabling the tcache, it pushes the block through the regular free path, where the
        // poisoning actually happens and where the block is not immediately recycled.
        pb.environment().put("GLIBC_TUNABLES",
                "glibc.malloc.perturb=" + FILL_BYTE + ":glibc.malloc.tcache_count=0");
        // Legacy equivalent, for glibc versions without tunables.
        pb.environment().put("MALLOC_PERTURB_", String.valueOf(FILL_BYTE));

        OutputAnalyzer output = ProcessTools.executeProcess(pb);
        output.reportDiagnosticSummary();
        if (output.getExitValue() == SKIPPED_EXIT_CODE) {
            throw new SkippedException("Child JVM could not run the test, see its output above");
        }
        output.shouldHaveExitValue(0);
    }
}
