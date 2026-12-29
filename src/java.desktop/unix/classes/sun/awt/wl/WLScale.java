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

import java.awt.Dimension;
import java.awt.Point;

// The following coordinate spaces are used:
//
// Java/AWT space: what the Component.getBounds() works in
// Surface-local space: defined by the compositor. Equivalent to Java space when debug scale is disabled
// Buffer/pixel space: physical pixels on the monitor, after monitor rotation is applied
// Compositor space: defined by the compositor (zxdg_output_v1.logical_size), may not match surface-local space, is only used for screencast

// display scale = the integer scale reported by wl_output; the real scale rounded up for fractionally
//                 scaled outputs, so only suitable where Wayland insists on an integer scale
//                 (wl_surface.set_buffer_scale), such as for cursors and drag icons
// surface scale = pixel size / surface size, as applied by the compositor; a multiple of 1/120
//                 (see wp_fractional_scale_v1) that may be fractional and equals the display scale
//                 on outputs with an integer scale. Stored exactly, as the numerator of that fraction.
// effective scale = surface scale, or debug scale if debug scale is enabled
public record WLScale(int display, int surfaceNum, double effective) {
    /**
     * The denominator of the fractions that wp_fractional_scale_v1 expresses scales in:
     * the scale a compositor applies to a surface is a multiple of 1/120.
     */
    public static final int SCALE_DEN = 120;

    /**
     * The scale the compositor applies to the surfaces, i.e. the number of pixels a surface-local
     * unit occupies on the screen; {@code surfaceNum / 120}, which may be fractional.
     */
    public double surface() {
        return (double) surfaceNum / SCALE_DEN;
    }

    // Java and surface units coincide unless the debug scale (sun.java2d.uiScale) makes the effective
    // scale differ from the surface one. The conversions below return the value unchanged in that case,
    // not only for speed: (value * effective / surface) is inexact for a fractional surface scale,
    // and floor/ceil would turn an error of one ulp into an error of a whole unit.

    public int javaToSurfaceDimension(int value) {
        double surface = surface();
        if (effective == surface) return value;
        return (int) Math.ceil(value * effective / surface);
    }

    public int javaToSurfacePosition(int value) {
        double surface = surface();
        if (effective == surface) return value;
        return (int) Math.floor(value * effective / surface);
    }

    public Dimension javaToSurface(Dimension dimension) {
        return new Dimension(javaToSurfaceDimension(dimension.width), javaToSurfaceDimension(dimension.height));
    }

    public Point javaToSurface(Point point) {
        return new Point(javaToSurfacePosition(point.x), javaToSurfacePosition(point.y));
    }

    public int surfaceToJavaDimension(int value) {
        double surface = surface();
        if (effective == surface) return value;
        return (int) Math.ceil(value * surface / effective);
    }

    public int surfaceToJavaPosition(int value) {
        double surface = surface();
        if (effective == surface) return value;
        return (int) Math.floor(value * surface / effective);
    }

    public Dimension surfaceToJava(Dimension dimension) {
        return new Dimension(surfaceToJavaDimension(dimension.width), surfaceToJavaDimension(dimension.height));
    }

    public Point surfaceToJava(Point point) {
        return new Point(surfaceToJavaPosition(point.x), surfaceToJavaPosition(point.y));
    }

    public int javaToPixelPosition(int value) {
        return (int) Math.floor(value * effective);
    }

    public int javaToPixelDimension(int value) {
        return (int) Math.ceil(value * effective);
    }

    public Dimension javaToPixel(Dimension dimension) {
        return new Dimension(javaToPixelDimension(dimension.width), javaToPixelDimension(dimension.height));
    }

    public Point javaToPixel(Point point) {
        return new Point(javaToPixelPosition(point.x), javaToPixelPosition(point.y));
    }

    /**
     * Converts a size in the Wayland surface-local units into the size of the buffer (in pixels)
     * that the compositor shows in that many surface units without resampling. The compositor
     * maps a surface unit to {@code surface()} pixels, which is fractional for fractionally scaled
     * outputs, and rounds the result halfway away from zero (see wp_fractional_scale_v1).
     */
    public int surfaceToPixelDimension(int value) {
        // Integer arithmetic: the floating-point product can fall just below an exact half
        // (50 * (138 / 120.0) = 57.49999...) and get rounded the wrong way
        return (int) ((value * (long) surfaceNum + SCALE_DEN / 2) / SCALE_DEN);
    }

    /**
     * Estimates the surface scale of an output as its pixel to logical size ratio, rounded
     * to 1/120ths; falls back to the wl_output integer scale when the logical size is unknown.
     */
    public static int estimateSurfaceScaleNum(Dimension pixelSize, Dimension logicalSize, int displayScale) {
        if (logicalSize == null || logicalSize.width <= 0 || logicalSize.height <= 0) {
            return displayScale * SCALE_DEN;
        }
        // The larger dimension is the least affected by the rounding of the logical size
        double ratio = pixelSize.width >= pixelSize.height
                ? (double) pixelSize.width / logicalSize.width
                : (double) pixelSize.height / logicalSize.height;
        int num = (int) Math.round(ratio * SCALE_DEN);
        return num > 0 ? num : displayScale * SCALE_DEN;
    }

    /**
     * Whether the given scale, in 1/120ths, is the same as this surface scale.
     */
    public boolean isSameSurfaceScale(int scaleNum) {
        return surfaceNum == scaleNum;
    }

    /**
     * Whether the given scale, in 1/120ths, is the same as this surface scale up to the error
     * of estimating the latter from the output's sizes, which is at most one step
     * of wp_fractional_scale_v1 (1/120).
     */
    public boolean isSimilarSurfaceScale(int scaleNum) {
        return Math.abs(surfaceNum - scaleNum) <= 1;
    }
}
