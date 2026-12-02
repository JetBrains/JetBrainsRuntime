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

// display scale = pixel size / surface size
// effective scale = display scale, or debug scale if debug scale is enabled
public record WLScale(int display, double effective) {
    public int javaToSurfaceDimension(int value) {
        return (int) Math.ceil(value * effective / display);
    }

    public int javaToSurfacePosition(int value) {
        return (int) Math.floor(value * effective / display);
    }

    public Dimension javaToSurface(Dimension dimension) {
        return new Dimension(javaToSurfaceDimension(dimension.width), javaToSurfaceDimension(dimension.height));
    }

    public Point javaToSurface(Point point) {
        return new Point(javaToSurfacePosition(point.x), javaToSurfacePosition(point.y));
    }

    public int surfaceToJavaDimension(int value) {
        return (int) Math.ceil(value * display / effective);
    }

    public int surfaceToJavaPosition(int value) {
        return (int) Math.floor(value * display / effective);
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
}
