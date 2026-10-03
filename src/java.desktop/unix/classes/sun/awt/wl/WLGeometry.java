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

public record WLGeometry(
        WLScale scale,
        int javaWidth,
        int javaHeight,
        int pixelWidth,
        int pixelHeight,
        int surfaceWidth,
        int surfaceHeight
) {
    public WLGeometry(WLScale scale) {
        this(scale, 0, 0, 0, 0, 0, 0);
    }

    public Dimension javaSize() {
        return new Dimension(javaWidth, javaHeight);
    }

    public Dimension pixelSize() {
        return new Dimension(pixelWidth, pixelHeight);
    }

    public Dimension surfaceSize() {
        return new Dimension(surfaceWidth, surfaceHeight);
    }

    // The pixel (buffer) size is always derived from the surface size: the buffer has to have exactly
    // as many pixels as the compositor maps the surface to, otherwise the compositor resamples
    // the buffer and the picture gets blurry (see WLScale.surfaceToPixelDimension()).

    public WLGeometry withScale(WLScale scale) {
        int surfaceWidth = scale.javaToSurfaceDimension(javaWidth);
        int surfaceHeight = scale.javaToSurfaceDimension(javaHeight);
        return new WLGeometry(
                scale,
                javaWidth,
                javaHeight,
                scale.surfaceToPixelDimension(surfaceWidth),
                scale.surfaceToPixelDimension(surfaceHeight),
                surfaceWidth,
                surfaceHeight
        );
    }

    public WLGeometry withJavaSize(int javaWidth, int javaHeight) {
        int surfaceWidth = scale.javaToSurfaceDimension(javaWidth);
        int surfaceHeight = scale.javaToSurfaceDimension(javaHeight);
        return new WLGeometry(
                scale,
                javaWidth,
                javaHeight,
                scale.surfaceToPixelDimension(surfaceWidth),
                scale.surfaceToPixelDimension(surfaceHeight),
                surfaceWidth,
                surfaceHeight
        );
    }

    public WLGeometry withSurfaceSize(int surfaceWidth, int surfaceHeight) {
        return new WLGeometry(
                scale,
                scale.surfaceToJavaDimension(surfaceWidth),
                scale.surfaceToJavaDimension(surfaceHeight),
                scale.surfaceToPixelDimension(surfaceWidth),
                scale.surfaceToPixelDimension(surfaceHeight),
                surfaceWidth,
                surfaceHeight
        );
    }
}
