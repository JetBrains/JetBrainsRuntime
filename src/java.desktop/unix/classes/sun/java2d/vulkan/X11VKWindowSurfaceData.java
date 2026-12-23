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

import sun.awt.X11ComponentPeer;
import sun.awt.X11GraphicsConfig;
import sun.java2d.SurfaceData;

import java.awt.*;

public class X11VKWindowSurfaceData extends VKSurfaceData {
    private native void initOps(int vkFormat);
    private native void initAsReplacement(X11VKWindowSurfaceData oldSD);
    private native void assignWindow(long window);

    private final X11ComponentPeer peer;
    // Keeps the shared VKWinSDOps alive through multiple Java instances of X11VKWindowSurfaceData
    private final Object nativeOpsDisposerReferent;

    X11VKWindowSurfaceData(X11ComponentPeer peer) {
        VKGraphicsConfig gc = (VKGraphicsConfig) peer.getGraphicsConfiguration();
        super(gc.getFormat(), peer.getColorModel().getTransparency(), WINDOW);

        X11GraphicsConfig x11gc = (X11GraphicsConfig) gc;
        int x11Scale = x11gc.getScale();

        this.peer = peer;
        Rectangle bounds = peer.getBounds();
        this.width = bounds.width * x11Scale;
        this.height = bounds.height * x11Scale;
        this.scale = x11Scale;

        revalidate(gc);

        SurfaceData oldSurfaceData = peer.getSurfaceData();
        if (oldSurfaceData instanceof X11VKWindowSurfaceData oldWindowSurfaceData) {
            nativeOpsDisposerReferent = oldWindowSurfaceData.nativeOpsDisposerReferent;
            initAsReplacement(oldWindowSurfaceData);
        } else {
            nativeOpsDisposerReferent = getDisposerReferent();
            initOps(gc.getFormat().getValue(peer.getColorModel().getTransparency()));
            assignWindow(peer.getWindow());
        }

        configure();
    }

    @Override
    public SurfaceData getReplacement() {
        return peer.getSurfaceData();
    }

    @Override
    public long getNativeResource(int resType) {
        return 0;
    }

    @Override
    public Rectangle getBounds() {
        return new Rectangle(width, height);
    }

    @Override
    public Object getDestination() {
        return peer.getTarget();
    }
}
