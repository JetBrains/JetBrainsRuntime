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


import sun.awt.SunToolkit;
import sun.java2d.BufferedSurfaceDataExt;
import sun.java2d.SunGraphics2D;
import sun.java2d.SurfaceData;
import sun.java2d.wl.WLSurfaceDataExt;
import sun.java2d.wl.WLSurfaceSizeListener;

import java.awt.Color;
import java.awt.geom.AffineTransform;

final class WLShadowImpl implements WLSurfaceSizeListener, WLShadow {
    private WLSubSurface shadowSurface; // protected by AWT lock
    private SurfaceData shadowSurfaceData;  // protected by AWT lock
    private boolean needsRepaint = true;  // protected by AWT lock
    private final int shadowSize;
    private boolean isActive;  // protected by AWT lock

    private volatile WLGeometry geometry;

    public WLShadowImpl(int shadowSize, WLGeometry area, WLGraphicsConfig gc) {
        this.shadowSize = shadowSize;
        this.resize(area);
        shadowSurfaceData = gc.createSurfaceData(this, this.geometry.pixelWidth(), this.geometry.pixelHeight());
    }

    @Override
    public int getSize() {
        return shadowSize;
    }

    @Override
    public void updateSurfaceSize() {
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";
        final WLGeometry geometry = this.geometry;

        shadowSurface.updateSurfaceSize(geometry.surfaceWidth(), geometry.surfaceHeight());
    }

    @Override
    public void resize(WLGeometry area) {
        geometry = area.withJavaSize(area.javaWidth() + shadowSize * 2, area.javaHeight() + shadowSize * 2);
    }

    @Override
    public void createSurface(WLMainSurface parent) {
        assert shadowSurface == null : "The shadow surface must not be created twice";
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";
        final WLGeometry geometry = this.geometry;

        int shadowOffset = -geometry.scale().javaToSurfacePosition(shadowSize);
        shadowSurface = new WLSubSurface(parent, shadowOffset, shadowOffset);
    }

    @Override
    public void commitSurface() {
        assert shadowSurface != null;
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";

        shadowSurface.commit();
    }

    @Override
    public void dispose() {
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";

        if (shadowSurface != null) {
            shadowSurface.dispose();
            shadowSurface = null;
        }

        SurfaceData oldShadowData = shadowSurfaceData;
        shadowSurfaceData = null;
        if (oldShadowData != null) {
            oldShadowData.invalidate();
        }
    }

    @Override
    public void hide() {
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";

        if (shadowSurface != null) {
            shadowSurface.dispose();
            shadowSurface = null;
        }
    }

    @Override
    public void updateSurfaceData(WLGraphicsConfig gc) {
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";
        final WLGeometry geometry = this.geometry;

        needsRepaint = true;
        SurfaceData.convertTo(WLSurfaceDataExt.class, shadowSurfaceData).revalidate(
                gc, geometry.pixelWidth(), geometry.pixelHeight());
    }

    @Override
    public void paint() {
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";
        final WLGeometry geometry = this.geometry;

        if (!needsRepaint) {
            return;
        }

        int width = geometry.javaWidth();
        int height = geometry.javaHeight();

        var g = new SunGraphics2D(shadowSurfaceData, Color.BLACK, new Color(0, true), null);
        try {
            // Clear the whole buffer in pixels: at a fractional scale it can be one pixel larger
            // than the area the painting below covers (see WLComponentPeer.clearWindow())
            AffineTransform tx = g.getTransform();
            g.setTransform(new AffineTransform());
            g.clearRect(0, 0, geometry.pixelWidth(), geometry.pixelHeight());
            g.setTransform(tx);
            WLShadowImage.forSize(shadowSize, isActive).paintTo(g, width, height);
        } finally {
            g.dispose();
        }

        needsRepaint = false;
    }

    @Override
    public void commitSurfaceData() {
        SurfaceData.convertTo(BufferedSurfaceDataExt.class, shadowSurfaceData).commit();
    }

    @Override
    public void notifyConfigured(boolean active, boolean maximized, boolean fullscreen) {
        assert shadowSurface != null;
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";

        needsRepaint |= active ^ isActive;

        isActive = active;
        boolean showShadow = !fullscreen && !maximized;
        if (showShadow) {
            if (!shadowSurface.hasSurfaceData()) {
                shadowSurface.associateWithSurfaceData(shadowSurfaceData);
            }
        } else {
            shadowSurface.hide();
            needsRepaint = false;
        }
        shadowSurface.commit();
    }
}
