/*
 * Copyright 2026 JetBrains s.r.o.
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

package sun.awt.wl;

import sun.java2d.SunGraphics2D;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.Kernel;
import java.util.Arrays;

class WLShadowImage {
    private static final Color activeColor = new Color(0, 0, 0, 0xA0);
    private static final Color inactiveColor = new Color(0, 0, 0, 0x40);
    private static final Color popupColor = new Color(0, 0, 0, 0x40);

    public static final int WINDOW_SHADOW_SIZE = 20;
    public static final int POPUP_SHADOW_SIZE = 10;

    public static final WLShadowImage windowShadowActive = new WLShadowImage(WINDOW_SHADOW_SIZE, activeColor);
    public static final WLShadowImage windowShadow = new WLShadowImage(WINDOW_SHADOW_SIZE, inactiveColor);
    public static final WLShadowImage popupShadow = new WLShadowImage(POPUP_SHADOW_SIZE, popupColor);

    private final BufferedImage image;
    private final int shadowSize;
    private final Color color;

    public WLShadowImage(int shadowSize, Color color) {
        this.shadowSize = shadowSize;
        this.color = color;
        image = create(shadowSize * 8, shadowSize * 8, shadowSize, shadowSize);
    }

    public static WLShadowImage forSize(int size, boolean active) {
        return switch (size) {
            case WINDOW_SHADOW_SIZE -> active ? windowShadowActive : windowShadow;
            case POPUP_SHADOW_SIZE -> popupShadow;
            default -> throw new IllegalArgumentException("Invalid shadow size: " + size);
        };
    }

    private BufferedImage create(int width, int height, int arc, int shadowSize) {
        var shadow = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        var g2d = shadow.createGraphics();
        g2d.setColor(color);
        g2d.fillRoundRect(shadowSize, shadowSize, width - 2 * shadowSize, height - 2 * shadowSize, arc, arc);

        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2d.setRenderingHint(RenderingHints.KEY_ALPHA_INTERPOLATION, RenderingHints.VALUE_ALPHA_INTERPOLATION_QUALITY);
        // Apply a Gaussian blur
        float[] blurKernel = createBlurKernel(shadowSize);
        ConvolveOp blurOp = new ConvolveOp(new Kernel(shadowSize, shadowSize, blurKernel), ConvolveOp.EDGE_NO_OP, null);
        shadow = blurOp.filter(shadow, null);

        g2d.dispose();
        return shadow;
    }

    private float[] createBlurKernel(int size) {
        float[] kernel = new float[size * size];
        float value = 1.0f / (size * size);
        Arrays.fill(kernel, value);
        return kernel;
    }

    public void paintTo(SunGraphics2D g, int width, int height) {
        // This is the size of the minimal square that fits a corner of the shadow
        int size = (int) Math.ceil(shadowSize * 2.5);

        if (width > 2 * size && height > 2 * size) {
            g.setColor(color);
            g.fillRect(size, size, width - 2 * size, height - 2 * size);
        }

        int lsize = size; // shadow width on the left
        int rsize = size; // shadow width on the right
        int tsize = size; // shadow height at the top
        int bsize = size; // shadow height at the bottom
        if (width <= 2 * size) {
            lsize = shadowSize + (width - 2 * shadowSize + 1) / 2;
            rsize = shadowSize + (width - 2 * shadowSize) / 2;
        }

        if (height <= 2 * size) {
            tsize = shadowSize + (height - 2 * shadowSize + 1) / 2;
            bsize = shadowSize + (height - 2 * shadowSize) / 2;
        }

        int shadowImageWidth = image.getWidth(null);
        int shadowImageHeight = image.getHeight(null);
        int horizGap = width - lsize - rsize;
        int vertGap = height - tsize - bsize;

        // top
        g.copyImage(image, 0, 0, 0, 0, lsize, tsize, null, null);
        g.clipRect(lsize, 0, horizGap, tsize);
        for (int i = 0; i < horizGap / shadowSize + 1; i++) {
            g.copyImage(image, lsize + i * shadowSize, 0, size, 0, shadowSize, tsize, null, null);
        }
        g.setClip(null);
        g.copyImage(image, width - rsize, 0, shadowImageWidth - rsize, 0, rsize, tsize, null, null);

        // bottom
        g.copyImage(image, 0, height - bsize, 0, shadowImageHeight - bsize, lsize, bsize, null, null);
        g.clipRect(lsize, height - bsize, horizGap, bsize);
        for (int i = 0; i < horizGap / shadowSize + 1; i++) {
            g.copyImage(image, lsize + i * shadowSize, height - bsize, size, shadowImageHeight - bsize, shadowSize, bsize, null, null);
        }
        g.setClip(null);
        g.copyImage(image, width - rsize, height - bsize, shadowImageWidth - rsize, shadowImageHeight - bsize, rsize, bsize, null, null);

        // left
        g.clipRect(0, tsize, lsize, vertGap);
        for (int i = 0; i < vertGap / shadowSize + 1; i++) {
            g.copyImage(image, 0, tsize + shadowSize * i, 0, size, lsize, shadowSize, null, null);
        }
        g.setClip(null);

        // right
        g.clipRect(width - rsize, tsize, rsize, vertGap);
        for (int i = 0; i < vertGap / shadowSize + 1; i++) {
            g.copyImage(image, width - rsize, tsize + shadowSize * i, shadowImageWidth - rsize, size, rsize, shadowSize, null, null);
        }
        g.setClip(null);
    }
}