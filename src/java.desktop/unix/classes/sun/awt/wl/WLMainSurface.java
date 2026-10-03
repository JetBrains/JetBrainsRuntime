/*
 * Copyright (c) 2022-2025, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2022-2025, JetBrains s.r.o.. All rights reserved.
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
import sun.java2d.SurfaceData;
import sun.util.logging.PlatformLogger;

public class WLMainSurface extends WLSurface {
    private static final PlatformLogger log = PlatformLogger.getLogger("sun.awt.wl.WLMainSurface");

    private final WLWindowPeer peer;

    // The numerator (in 1/120ths) of the scale the compositor has most recently announced for this surface
    // with wp_fractional_scale_v1.preferred_scale, or 0 if none has been received (yet). Protected by AWT lock.
    private int preferredScaleNumerator;

    public WLMainSurface(WLWindowPeer peer) {
        this.peer = peer;
    }

    public WLWindowPeer getPeer() {
        return peer;
    }

    @Override
    void notifyEnteredOutput(WLOutput output) {
        super.notifyEnteredOutput(output);
        // The compositor may have announced the scale of this surface before the surface entered any output
        applyPreferredScale();
    }

    @Override
    void notifyPreferredScale(int scaleNumerator) {
        // Called from native code whenever the compositor announces the scale it applies to this surface
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";

        if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine(String.format("%s: compositor prefers scale %d/%d for %s", this, scaleNumerator,
                    WLScale.FRACTIONAL_SCALE_DENOMINATOR, peer));
        }
        preferredScaleNumerator = scaleNumerator;
        applyPreferredScale();
    }

    /**
     * Makes sure the output this surface is shown on has the exact scale the compositor applies
     * to this surface, if known. The scale of an output is normally estimated from its physical and
     * logical sizes, and the compositor's value, which is exact, confirms or refines that estimate.
     * The refined output then updates its graphics device and the windows on it, exactly as for any
     * other change of the output's configuration (see WLOutput.setExactSurfaceScale()).
     * The output to refine is the one whose scale agrees with the announced one up to the error of
     * the estimate, preferably the output the peer currently renders for. If this surface is on no
     * such output, the announcement is left for the 'enter' event of that output to act upon
     * (see notifyEnteredOutput()), as the compositors tend to announce the new scale before
     * the surface enters the output.
     */
    private void applyPreferredScale() {
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";

        if (preferredScaleNumerator == 0) return;
        double scale = (double) preferredScaleNumerator / WLScale.FRACTIONAL_SCALE_DENOMINATOR;

        WLGraphicsDevice currentDevice = ((WLGraphicsConfig) peer.getGraphicsConfiguration()).getDevice();
        WLOutput currentOutput = currentDevice.getOutput();

        WLOutput outputWithScale = null;
        for (WLOutput output : getOutputs()) {
            WLOutputState state = output.getState();
            if (state == null || !state.scale().isSimilarSurfaceScale(scale)) continue;
            if (output == currentOutput) {
                outputWithScale = output;
                break;
            }
            if (outputWithScale == null) {
                outputWithScale = output;
            }
        }

        if (outputWithScale != null) {
            outputWithScale.setExactSurfaceScale(scale); // Confirms or refines the estimated scale
        } else if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine(String.format("%s: no output of %s has the scale %f preferred by the compositor, ignoring",
                    this, peer, scale));
        }
    }

    public void activateByAnotherSurface(long serial, long activatingSurfacePtr) {
        assert SunToolkit.isAWTLockHeldByCurrentThread() : "This method must be invoked while holding the AWT lock";
        assertIsValid();

        nativeActivate(getNativePtr(), serial, activatingSurfacePtr);
    }

    @Override
    public void associateWithSurfaceData(SurfaceData data) {
        super.associateWithSurfaceData(data);
        WLToolkit.registerWLSurface(getWlSurfacePtr(), peer);
    }

    @Override
    public void dispose() {
        if (isValid) {
            // A surface is disposed when the window is hidden while the peer remains alive,
            // so stop here rather than in WLWindowPeer.dispose().
            peer.stopKineticScrolling(true);
            WLToolkit.unregisterWLSurface(getWlSurfacePtr());
            super.dispose();
        }
    }

    private native void nativeActivate(long ptr, long serial, long activatingSurfacePtr);
}
