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
//                 on outputs with an integer scale
// effective scale = surface scale, or debug scale if debug scale is enabled
public record WLScale(int display, double surface, double effective) {
    /**
     * The denominator of the fractions that wp_fractional_scale_v1 expresses scales in:
     * the scale a compositor applies to a surface is a multiple of 1/120.
     */
    public static final int FRACTIONAL_SCALE_DENOMINATOR = 120;

    public int javaToSurfaceDimension(int value) {
        return (int) Math.ceil(value * effective / surface);
    }

    public int javaToSurfacePosition(int value) {
        return (int) Math.floor(value * effective / surface);
    }

    public Dimension javaToSurface(Dimension dimension) {
        return new Dimension(javaToSurfaceDimension(dimension.width), javaToSurfaceDimension(dimension.height));
    }

    public Point javaToSurface(Point point) {
        return new Point(javaToSurfacePosition(point.x), javaToSurfacePosition(point.y));
    }

    public int surfaceToJavaDimension(int value) {
        return (int) Math.ceil(value * surface / effective);
    }

    public int surfaceToJavaPosition(int value) {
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
     * maps a surface unit to {@code surface} pixels, which is fractional for fractionally scaled
     * outputs, and rounds the result halfway away from zero (see wp_fractional_scale_v1).
     */
    public int surfaceToPixelDimension(int value) {
        return (int) Math.round(value * surface);
    }

    /**
     * Whether the given scale is the same as this surface scale, both being multiples of 1/120.
     */
    public boolean isSameSurfaceScale(double scale) {
        return Math.abs(surface - scale) * FRACTIONAL_SCALE_DENOMINATOR < 0.5;
    }

    /**
     * Whether the given scale is the same as this surface scale up to the error of estimating
     * the latter from the output's sizes, which is at most one step of wp_fractional_scale_v1 (1/120).
     */
    public boolean isSimilarSurfaceScale(double scale) {
        return Math.abs(surface - scale) * FRACTIONAL_SCALE_DENOMINATOR < 1.5;
    }
}
