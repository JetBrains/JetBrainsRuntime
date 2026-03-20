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

import java.util.ArrayDeque;

/**
 * Estimates scroll velocity from displacement samples and advances a two-dimensional kinetic scroll.
 * All displacements passed to this class and returned from it must use the same units. The estimated
 * velocity uses those units per second.
 *
 * <p>The motion follows exponential decay, {@code v(t) = v0 * exp(-f * t)}, with a friction
 * coefficient of 4 per second. Samples from the most recent 150 milliseconds determine the initial
 * velocity. A fling starts only when its estimated speed is at least 50 units per second, is limited
 * to 8,000 units per second, and ends when its speed falls below 10 units per second. Starting a new
 * fling in the same direction may add some remaining velocity from the previous fling.
 *
 * <p>Timestamps are expressed in milliseconds modulo 2^32; wraparound is handled when calculating
 * elapsed time. The interval between timestamps used together must be less than 2^31 milliseconds
 * for their ordering to be unambiguous.
 *
 * <p>A typical call sequence is {@link #addSample(long, double, double)} for each displacement,
 * {@link #startFling(long)} when input ends, and then repeated calls to {@link #advance(double)}.
 * The distances produced by the most recent advance are available from
 * {@link #getLastStepDistanceX()} and {@link #getLastStepDistanceY()}. The final advance can return
 * {@code false} while still producing a final displacement.
 *
 * <p>This class is not thread-safe. Use it from one thread or provide external synchronization.
 */
public final class KineticScrollPhysics {
    private static final long UINT32_MASK = 0xFFFFFFFFL;
    private static final long VELOCITY_WINDOW_MS = 150;
    private static final double FRICTION = 4.0;
    private static final double MIN_START_VELOCITY = 50;
    private static final double MAX_VELOCITY = 8000;
    private static final double STOP_VELOCITY = 10;
    private static final double VELOCITY_ACCUMULATION_FLOOR = 0.33;
    private static final double VELOCITY_ACCUMULATION_CEIL = 1.0;
    private static final double VELOCITY_ACCUMULATION_MAX = 6.0;

    private record Sample(long timeMs, double dx, double dy) {}

    private final ArrayDeque<Sample> samples = new ArrayDeque<>();

    private double velocityX;
    private double velocityY;
    private long startTimeMs;
    private double elapsedSeconds;
    private double positionX;
    private double positionY;
    private double deltaX;
    private double deltaY;

    /** Creates a new kinetic scroll physics model. */
    public KineticScrollPhysics() {}

    /**
     * Adds a displacement sample at the specified timestamp.
     *
     * @param timeMs sample time in milliseconds modulo 2^32
     * @param dx horizontal displacement since the preceding sample
     * @param dy vertical displacement since the preceding sample
     */
    public void addSample(long timeMs, double dx, double dy) {
        dropSamplesOlderThanWindow(timeMs);
        samples.addLast(new Sample(timeMs & UINT32_MASK, dx, dy));
    }

    /**
     * Removes all displacement samples without changing the state of a fling already in progress.
     */
    public void clearSamples() {
        samples.clear();
    }

    /**
     * Starts a fling using the recent displacement samples.
     *
     * <p>The velocity is estimated through {@code stopTimeMs}, so a pause between the last sample
     * and this call reduces the resulting speed. This method may add remaining velocity from an
     * active fling when the new fling is in the same direction.
     *
     * @param stopTimeMs time when the input ended, in milliseconds modulo 2^32
     * @return {@code true} if the samples produce a fling at or above the minimum start speed
     */
    public boolean startFling(long stopTimeMs) {
        // The velocity the previous fling would have by now, zero if it has finished.
        final double lastDecay = Math.exp(-FRICTION * ((stopTimeMs - startTimeMs) & UINT32_MASK) / 1000);
        final double lastVelocityX = velocityX * lastDecay;
        final double lastVelocityY = velocityY * lastDecay;
        stop();
        dropSamplesOlderThanWindow(stopTimeMs);
        if (samples.size() < 2) {
            return false;
        }
        // Measure up to the stop so that a pause before input ends slows the fling down.
        final long intervalMs = (stopTimeMs - samples.getFirst().timeMs) & UINT32_MASK;
        if (intervalMs == 0) {
            return false;
        }

        // first sample delta happened before its timestamp, so don't count it in distance
        double distanceX = -samples.getFirst().dx;
        double distanceY = -samples.getFirst().dy;
        for (Sample sample : samples) {
            distanceX += sample.dx;
            distanceY += sample.dy;
        }
        final double vx = accumulateVelocity(distanceX * 1000 / intervalMs, lastVelocityX);
        final double vy = accumulateVelocity(distanceY * 1000 / intervalMs, lastVelocityY);
        final double v = Math.hypot(vx, vy);
        if (v < MIN_START_VELOCITY) {
            return false;
        }
        final double clamp = Math.min(1, MAX_VELOCITY / v);
        velocityX = vx * clamp;
        velocityY = vy * clamp;
        startTimeMs = stopTimeMs;
        return true;
    }

    private static double accumulateVelocity(double velocity, double lastVelocity) {
        if (lastVelocity == 0 || (velocity >= 0) != (lastVelocity >= 0) ||
                Math.abs(velocity) < Math.abs(lastVelocity) * VELOCITY_ACCUMULATION_FLOOR) {
            return velocity;
        }
        final double minVelocity = lastVelocity * VELOCITY_ACCUMULATION_FLOOR;
        final double maxVelocity = lastVelocity * VELOCITY_ACCUMULATION_CEIL;
        final double multiplier = (velocity - minVelocity) / (maxVelocity - minVelocity);
        return velocity + lastVelocity * Math.min(multiplier, VELOCITY_ACCUMULATION_MAX);
    }

    /**
     * Advances a fling by the specified elapsed time.
     *
     * @param elapsedMs elapsed time in milliseconds since the previous call; negative values are
     *                  treated as zero
     * @return {@code true} if the fling remains active after the advance
     */
    public boolean advance(double elapsedMs) {
        deltaX = 0;
        deltaY = 0;
        if (!isFlinging()) {
            return false;
        }

        elapsedSeconds += Math.max(0, elapsedMs) / 1000;
        final double decay = Math.exp(-FRICTION * elapsedSeconds);
        final boolean finished = Math.hypot(velocityX, velocityY) * decay < STOP_VELOCITY;
        final double travelled = 1 - decay;
        deltaX = velocityX / FRICTION * travelled - positionX;
        deltaY = velocityY / FRICTION * travelled - positionY;
        positionX += deltaX;
        positionY += deltaY;
        if (finished) {
            stop();
        }
        return !finished;
    }

    /**
     * Returns the horizontal distance produced by the most recent call to {@link #advance(double)}.
     *
     * @return horizontal displacement in the same units as the samples
     */
    public double getLastStepDistanceX() {
        return deltaX;
    }

    /**
     * Returns the vertical distance produced by the most recent call to {@link #advance(double)}.
     *
     * @return vertical displacement in the same units as the samples
     */
    public double getLastStepDistanceY() {
        return deltaY;
    }

    /**
     * Returns whether a fling has non-zero velocity.
     *
     * @return {@code true} if a fling is in progress
     */
    public boolean isFlinging() {
        return velocityX != 0 || velocityY != 0;
    }

    /**
     * Stops the current fling and clears its velocity, while retaining displacement samples.
     */
    public void stop() {
        velocityX = 0;
        velocityY = 0;
        elapsedSeconds = 0;
        positionX = 0;
        positionY = 0;
    }

    private void dropSamplesOlderThanWindow(long timeMs) {
        while (!samples.isEmpty() && ((timeMs - samples.getFirst().timeMs) & UINT32_MASK) > VELOCITY_WINDOW_MS) {
            samples.removeFirst();
        }
    }
}
