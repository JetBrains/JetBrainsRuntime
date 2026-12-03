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

package sun.awt;

/**
 * Accumulates partial wheel rotations until they add up to one or more whole rotations.
 * For example, four fractional inputs of {@code 0.2}, {@code 0.1}, {@code 0.4}, and
 * {@code 0.4} produce one whole rotation and leave a remainder of {@code 0.1}.
 *
 * <p>Fractional rotations and 1/120-step rotations are accumulated separately. Call
 * {@link #reset()} when a scroll sequence ends or before reusing this object for a different
 * input stream, so unrelated partial rotations are not combined.
 *
 * <p>Each public method is synchronized, so individual calls are thread-safe. If a sequence of
 * calls must be atomic as a whole, the caller must provide additional synchronization.
 */
public final class MouseWheelRoundRotationsAccumulator {
    /** Creates an accumulator with no pending wheel rotations. */
    public MouseWheelRoundRotationsAccumulator() {}

    /**
     * Adds a fractional number of wheel rotations and returns any whole rotations accumulated.
     *
     * @param fractionalRotations fractional number of wheel rotations
     * @return whole rotations produced by this call, truncating toward zero
     * @see #accumulateSteps120Rotations
     */
    public synchronized int accumulateFractionalRotations(double fractionalRotations) {
        accumulatedFractionalRotations += fractionalRotations;
        final int result = (int)accumulatedFractionalRotations;
        accumulatedFractionalRotations -= result;
        return result;
    }

    /**
     * Adds wheel rotation units where 120 units represent one whole rotation.
     *
     * @param steps120Rotations number of 1/120 parts of a rotation; for example, 30 is one
     *                          quarter of a rotation, 240 is two rotations, and -240 is two
     *                          rotations in the negative direction
     * @return whole rotations produced by this call, retaining any remainder
     * @see #accumulateFractionalRotations
     */
    public synchronized int accumulateSteps120Rotations(int steps120Rotations) {
        accumulatedSteps120Rotations += steps120Rotations;
        final int result = accumulatedSteps120Rotations / 120;
        accumulatedSteps120Rotations %= 120;
        return result;
    }

    /** Clears the remainders retained by both accumulation methods. */
    public synchronized void reset() {
        accumulatedFractionalRotations = 0;
        accumulatedSteps120Rotations = 0;
    }

    private double accumulatedFractionalRotations;
    private int accumulatedSteps120Rotations;
}
