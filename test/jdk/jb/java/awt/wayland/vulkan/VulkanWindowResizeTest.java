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

import sun.java2d.vulkan.VKEnv;

import java.awt.Canvas;
import java.awt.Color;
import java.awt.Component;
import java.awt.EventQueue;
import java.awt.Frame;
import java.awt.Graphics;
import java.awt.GraphicsConfiguration;
import java.awt.Rectangle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

/*
 * @test
 * @summary Repeatedly resizes and repaints a Vulkan Wayland window (JBR-10755)
 * @requires os.family == "linux"
 * @modules java.desktop/sun.java2d.vulkan:+open
 * @run main/othervm -Dawt.toolkit.name=WLToolkit -Dsun.java2d.vulkan=True --add-opens java.desktop/java.awt=ALL-UNNAMED --add-opens java.desktop/sun.awt.wl=ALL-UNNAMED --add-opens java.desktop/sun.java2d.vulkan=ALL-UNNAMED VulkanWindowResizeTest
 */
public class VulkanWindowResizeTest {
    private static final long PAINT_TIMEOUT_SECONDS = 15;

    private static final class PaintCanvas extends Canvas {
        private int paintCount;

        @Override
        public void paint(Graphics g) {
            g.setColor(Color.BLUE);
            g.fillRect(0, 0, getWidth(), getHeight());
            synchronized (this) {
                paintCount++;
                notifyAll();
            }
        }

        synchronized int getPaintCount() {
            return paintCount;
        }

        synchronized void awaitPaint(int expectedCount) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PAINT_TIMEOUT_SECONDS);
            while (paintCount < expectedCount) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new RuntimeException("Timed out waiting for window paint");
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (System.getenv("WAYLAND_DISPLAY") == null) {
            System.out.println("No Wayland session, skipping test");
            return;
        }
        if (java.awt.GraphicsEnvironment.isHeadless()) {
            System.out.println("Headless environment, skipping test");
            return;
        }
        if (!VKEnv.isVulkanEnabled()) {
            System.out.println("Vulkan is not enabled, skipping test");
            return;
        }

        Frame frame = new Frame("JBR-10755 Vulkan resize reproducer");
        PaintCanvas canvas = new PaintCanvas();
        try {
            EventQueue.invokeAndWait(() -> {
                frame.add(canvas);
                frame.setSize(360, 280);
                frame.setVisible(true);
            });
            canvas.awaitPaint(1);
            EventQueue.invokeAndWait(() -> { });

            Object surfaceData = getSurfaceData(frame);
            if (!surfaceData.getClass().getName().equals("sun.java2d.vulkan.WLVKWindowSurfaceData")) {
                throw new RuntimeException("Expected a Wayland Vulkan window surface, got " +
                        surfaceData.getClass().getName());
            }

            Method configure = Class.forName("sun.java2d.vulkan.VKSurfaceData")
                    .getDeclaredMethod("configure");
            configure.setAccessible(true);
            boolean configureReportsReadiness = configure.getReturnType() == boolean.class
                    || configure.getReturnType() == Boolean.class;
            if (!configureReportsReadiness) {
                System.out.println("VKSurfaceData.configure() does not report readiness; " +
                        "skipping allocation assertions");
            }
            Method revalidate = surfaceData.getClass().getMethod("revalidate",
                    GraphicsConfiguration.class, int.class, int.class, int.class);
            revalidate.setAccessible(true);
            Method getNativeBounds = surfaceData.getClass().getMethod("getNativeBounds");

            Rectangle bounds = (Rectangle) getNativeBounds.invoke(surfaceData);
            Object initialConfigureResult = configure.invoke(surfaceData);
            if (configureReportsReadiness && !Boolean.TRUE.equals(initialConfigureResult)) {
                throw new RuntimeException("Initial Vulkan window surface is not ready");
            }

            Field scaleField = Class.forName("sun.java2d.vulkan.VKSurfaceData")
                    .getDeclaredField("scale");
            scaleField.setAccessible(true);
            int scale = Math.max(1, (int) Math.round(scaleField.getDouble(surfaceData)));

            GraphicsConfiguration gc = frame.getGraphicsConfiguration();
            revalidate.invoke(surfaceData, gc, bounds.width + 37, bounds.height + 29, scale);
            Object resizedConfigureResult = configure.invoke(surfaceData);
            if (configureReportsReadiness && Boolean.TRUE.equals(resizedConfigureResult)) {
                throw new RuntimeException("A resized, unused window surface was allocated eagerly");
            }

            revalidate.invoke(surfaceData, gc, bounds.width, bounds.height, scale);
            Object restoredConfigureResult = configure.invoke(surfaceData);
            if (configureReportsReadiness && !Boolean.TRUE.equals(restoredConfigureResult)) {
                throw new RuntimeException("Restoring the live window surface did not reuse its image");
            }

            int[][] sizes = {
                    {640, 480},
                    {480, 360},
                    {700, 500},
                    {400, 300},
                    {600, 440},
                    {360, 280}
            };
            for (int[] size : sizes) {
                int expectedPaint = canvas.getPaintCount() + 1;
                EventQueue.invokeAndWait(() -> {
                    frame.setSize(size[0], size[1]);
                    canvas.repaint();
                });
                canvas.awaitPaint(expectedPaint);
                EventQueue.invokeAndWait(() -> { });
                Object resizeResult = configure.invoke(surfaceData);
                if (configureReportsReadiness && !Boolean.TRUE.equals(resizeResult)) {
                    throw new RuntimeException("Vulkan window surface was not ready after resize to " +
                            size[0] + "x" + size[1]);
                }
            }
        } finally {
            EventQueue.invokeAndWait(frame::dispose);
        }
    }

    private static Object getSurfaceData(Component component) throws ReflectiveOperationException {
        Field peerField = Component.class.getDeclaredField("peer");
        peerField.setAccessible(true);
        Object peer = peerField.get(component);
        if (peer == null) {
            throw new RuntimeException("Window has no AWT peer");
        }

        for (Class<?> type = peer.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field surfaceDataField = type.getDeclaredField("surfaceData");
                surfaceDataField.setAccessible(true);
                Object surfaceData = surfaceDataField.get(peer);
                if (surfaceData == null) {
                    throw new RuntimeException("Window peer has no surface data");
                }
                return surfaceData;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new RuntimeException("Could not find surface data in the AWT peer");
    }
}