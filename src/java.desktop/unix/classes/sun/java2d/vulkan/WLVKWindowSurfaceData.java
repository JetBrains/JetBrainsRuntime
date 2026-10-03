/*
 * Copyright 2025 JetBrains s.r.o.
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

import java.awt.Component;
import java.awt.GraphicsConfiguration;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.Objects;

import sun.awt.wl.WLComponentPeer;
import sun.awt.wl.WLGeometry;
import sun.java2d.SurfaceData;
import sun.java2d.wl.WLPixelGrabberExt;
import sun.java2d.wl.WLSurfaceDataExt;
import sun.java2d.wl.WLSurfaceSizeListener;

public class WLVKWindowSurfaceData extends VKSurfaceData
        implements WLPixelGrabberExt, WLSurfaceDataExt {
    private final Component target; // optional
    private final WLSurfaceSizeListener sizeListener;

    private native void initOps(int format);

    private native void assignWlSurface(long surfacePtr);

    public WLVKWindowSurfaceData(WLComponentPeer peer) {
        VKGraphicsConfig gc = (WLVKGraphicsConfig) peer.getGraphicsConfiguration();
        super(gc.getFormat(), peer.getColorModel().getTransparency(), WINDOW);
        this.target = peer.getTarget();
        this.sizeListener = peer;
        this.scale = gc.getFractionalScale();
        final WLGeometry geometry = peer.getGeometry();
        this.width = geometry.pixelWidth();
        this.height = geometry.pixelHeight();

        revalidate(gc);
        initOps(getFormat().getValue(getTransparency()));
    }

    public WLVKWindowSurfaceData(WLSurfaceSizeListener sizeListener, int width, int height, WLVKGraphicsConfig gc) {
        Objects.requireNonNull(sizeListener);
        Objects.requireNonNull(gc);

        super(gc.getFormat(), gc.getColorModel().getTransparency(), WINDOW);
        this.target = null;
        this.sizeListener = sizeListener;
        this.scale = gc.getFractionalScale();
        revalidate(gc);
        this.width = width;
        this.height = height;

        initOps(getFormat().getValue(getTransparency()));
    }

    public SurfaceData getReplacement() {
        return null;
    }

    @Override
    public long getNativeResource(int resType) {
        return 0;
    }

    public Rectangle getBounds() {
        return new Rectangle(width, height);
    }

    /**
     * Returns destination Component associated with this SurfaceData.
     */
    public Object getDestination() {
        // NB: optional; could be null
        return target;
    }

    @Override
    public void assignSurface(long surfacePtr) {
        assignWlSurface(surfacePtr);
        if (surfacePtr != 0) configure();
    }

    @Override
    public void revalidate(GraphicsConfiguration gc, int width, int height) {
        // The scale must agree with gc.getDefaultTransform(), which is what Java2D renders with;
        // it is fractional on outputs with a fractional scale (see WLScale.surface()).
        this.width = width;
        this.height = height;
        this.scale = ((VKGraphicsConfig) gc).getFractionalScale();
        revalidate((VKGraphicsConfig) gc);
        configure();
    }

    private void bufferAttached() {
        // Called from the native code when a buffer has just been attached to this surface
        // but the surface has not been committed yet.
        sizeListener.updateSurfaceSize();
    }
    public int getRGBPixelAt(int x, int y) {
        Rectangle r = getBounds();
        if (x < r.x || x >= r.x + r.width || y < r.y || y >= r.y + r.height) {
            throw new ArrayIndexOutOfBoundsException("x,y outside of buffer bounds");
        }

        BufferedImage image = getSnapshot(x, y, 1, 1);
        return image.getRGB(0, 0);
    }

    public int [] getRGBPixelsAt(Rectangle bounds) {
        Rectangle r = getBounds();

        if ((long)bounds.width * (long)bounds.height > Integer.MAX_VALUE) {
            throw new IndexOutOfBoundsException("Dimensions (width=" + bounds.width +
                    " height=" + bounds.height + ") are too large");
        }

        Rectangle b = bounds.intersection(r);

        if (b.isEmpty()) {
            throw new IndexOutOfBoundsException("Requested bounds are outside of surface bounds");
        }

        BufferedImage image = getSnapshot(b.x, b.y, b.width, b.height);
        int [] pixels = new int[b.width * b.height];
        image.getRGB(0, 0, b.width, b.height, pixels, 0, b.width);
        return pixels;
    }
}