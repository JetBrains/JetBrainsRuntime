/*
 * Copyright 2024 JetBrains s.r.o.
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
import sun.java2d.vulkan.VKGPU;

import java.awt.*;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.awt.image.VolatileImage;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/*
 * @test
 * @requires os.family == "linux" | os.family == "windows"
 * @summary JBR-10860 Verifies that drawImage paints under a rotated transform and a non-rectangular clip
 * @modules java.desktop/sun.java2d.vulkan
 * @run main/othervm -Djava.awt.headless=true -Dsun.java2d.vulkan=True -Dsun.java2d.vulkan.leOptimizations=true VulkanRotatedClippedImageTest
 * @run main/othervm -Djava.awt.headless=true -Dsun.java2d.vulkan=True -Dsun.java2d.vulkan.leOptimizations=false VulkanRotatedClippedImageTest
 */


public class VulkanRotatedClippedImageTest {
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

    public static void main(String[] args) {
        if (!checkVulkanEnabled()) {
            return;
        }

        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D ig = image.createGraphics();
        ig.setColor(Color.RED);
        ig.fillRect(0, 0, 16, 16);
        ig.dispose();

        Map<String, BiConsumer<Graphics2D, BufferedImage>> cases = makeTestCases();

        boolean failed = false;
        for (var vkgc : VKEnv.getDevices().flatMap(VKGPU::getOffscreenGraphicsConfigs).toList()) {
            GraphicsConfiguration gc = (GraphicsConfiguration) vkgc;
            System.out.println("Testing " + vkgc.descriptorString());
            for (Map.Entry<String, BiConsumer<Graphics2D, BufferedImage>> c : cases.entrySet()) {
                VolatileImage vi = gc.createCompatibleVolatileImage(40, 40, Transparency.TRANSLUCENT);
                Graphics2D g = vi.createGraphics();
                g.setComposite(AlphaComposite.Clear);
                g.fillRect(0, 0, 40, 40);
                g.setComposite(AlphaComposite.SrcOver);
                c.getValue().accept(g, image);
                g.dispose();

                BufferedImage snapshot = vi.getSnapshot();
                int painted = snapshot.getRGB(PAINTED.x, PAINTED.y);
                int clipped = snapshot.getRGB(CLIPPED.x, CLIPPED.y);
                int empty = snapshot.getRGB(EMPTY.x, EMPTY.y);
                boolean ok = isRed(painted) && isTransparent(clipped) && isTransparent(empty);
                failed |= !ok;
                System.out.printf("  %-36s %s (painted=%08x, clipped=%08x, empty=%08x)%n",
                        c.getKey(), ok ? "ok" : "WRONG", painted, clipped, empty);
            }
        }
        if (failed) throw new RuntimeException("Test failed: some images were not rendered correctly");
    }

    private static boolean isRed(int argb) {
        return (argb >>> 24) > 200 && ((argb >> 16) & 0xFF) > 200 && ((argb >> 8) & 0xFF) < 50 && (argb & 0xFF) < 50;
    }

    private static boolean isTransparent(int argb) {
        return (argb >>> 24) == 0;
    }

    // Every case paints the same picture in device space, so all cases share the probes.
    // The 16x16 red image is centered near (11, 20), upright or rotated around the origin.
    // The clip cuts off the upper left part of the image and extends beyond its lower right part.
    private static final Point PAINTED = new Point(14, 22); // Inside the image and the clip.
    private static final Point CLIPPED = new Point(7, 18);  // Inside the image, outside the clip.
    private static final Point EMPTY = new Point(23, 27);   // Inside the clip, outside the image.

    private static Map<String, BiConsumer<Graphics2D, BufferedImage>> makeTestCases() {
        Shape deviceClip = new Ellipse2D.Double(8, 16, 24, 18);
        Map<String, BiConsumer<Graphics2D, BufferedImage>> cases = new LinkedHashMap<>();
        cases.put("rotate 30, ellipse clip, drawImage", (g, img) -> {
            g.rotate(Math.toRadians(30));
            g.clip(new Ellipse2D.Double(19, 3, 22, 18));
            g.drawImage(img, 12, 4, null);
        });
        cases.put("ellipse clip, rotate 30, drawImage", (g, img) -> {
            g.clip(deviceClip);
            g.rotate(Math.toRadians(30));
            g.drawImage(img, 12, 4, null);
        });
        cases.put("rotate 45, ellipse clip, drawImage", (g, img) -> {
            g.rotate(Math.toRadians(45));
            g.clip(new Ellipse2D.Double(21, -4, 24, 18));
            g.drawImage(img, 15, 0, null);
        });
        cases.put("rotate 30, ellipse clip, fillRect", (g, img) -> {
            g.rotate(Math.toRadians(30));
            g.clip(new Ellipse2D.Double(19, 3, 22, 18));
            g.setColor(Color.RED);
            g.fillRect(12, 4, 16, 16);
        });
        cases.put("no rotate, ellipse clip, drawImage", (g, img) -> {
            g.clip(deviceClip);
            g.drawImage(img, 2, 10, null);
        });
        cases.put("scale 2, ellipse clip, drawImage", (g, img) -> {
            g.scale(2, 2);
            g.clip(new Ellipse2D.Double(4, 8, 12, 9));
            g.drawImage(img, 1, 5, 8, 8, null);
        });
        cases.put("rect clip, rotate 30, drawImage", (g, img) -> {
            g.clipRect(11, 11, 24, 24);
            g.rotate(Math.toRadians(30));
            g.drawImage(img, 12, 4, null);
        });
        return cases;
    }
}
