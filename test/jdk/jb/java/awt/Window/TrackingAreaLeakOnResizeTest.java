/*
 * Copyright 2026 JetBrains s.r.o.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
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
 */

import java.awt.Frame;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import sun.awt.AWTAccessor;
import sun.lwawt.LWWindowPeer;
import sun.lwawt.macosx.CPlatformWindow;
import sun.lwawt.macosx.CThreading;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/*
 * @test
 * @summary Regression test for JBR-10981 [macOS 27] Every window resize leaks an NSTrackingArea,
 *          delaying mouse events. Based on the reproducer attached to the issue
 *          (SlowMouseEnterAfterResize.java): resizes a frame with Frame.setSize in a loop and measures
 *          how long MOUSE_ENTERED takes to arrive. On macOS 26+ every -[NSWindow setMinSize:]/-setMaxSize:
 *          issued after a size change makes AppKit add a new tracking area to the frame view
 *          (-[NSWindow _updateRoundedCornersUnifiedTrackingArea]) without removing the previous one;
 *          AWT re-sends unchanged min/max constraints on every reshape, so the areas pile up.
 * @requires os.family == "mac"
 * @key headful
 * @modules java.desktop/sun.awt
 *          java.desktop/sun.lwawt
 *          java.desktop/sun.lwawt.macosx
 * @run main/othervm --enable-native-access=ALL-UNNAMED TrackingAreaLeakOnResizeTest
 */
public class TrackingAreaLeakOnResizeTest {
    /** The reporter used 50; 10 is enough to show the leak and keeps the test under a minute. */
    private static final int ITERATIONS = 10;
    /** Frame.setSize calls per iteration, as in the reporter's reproducer. */
    private static final int RESIZES = 2000;
    /**
     * Maximum share of reshapes allowed to leave a tracking area behind. Even without AWT's redundant
     * setMinSize:/setMaxSize: calls, AppKit leaks the same area from its display cycle
     * (-[NSFrameView updateTrackingAreas]) once per frame drawn during the loop, which is about 1 in
     * 10 reshapes at 120 Hz. With the redundant calls about half of all reshapes leak.
     */
    private static final double MAX_LEAK_RATIO = 0.25;
    /** How long to wait for MOUSE_ENTERED before giving up. */
    private static final long ENTER_TIMEOUT_MS = 10_000;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup OBJC =
            SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global());
    private static final MethodHandle SEL_REGISTER_NAME = LINKER.downcallHandle(
            OBJC.find("sel_registerName").orElseThrow(), FunctionDescriptor.of(ADDRESS, ADDRESS));
    // id objc_msgSend(id self, SEL op) -- used only for selectors returning an object or NSUInteger
    private static final MethodHandle MSG_SEND = LINKER.downcallHandle(
            OBJC.find("objc_msgSend").orElseThrow(), FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, ADDRESS));

    private static final Semaphore mouseEntered = new Semaphore(0);
    private static Frame frame;

    public static void main(String[] args) throws Throwable {
        Robot robot = new Robot();
        AtomicInteger reshapes = new AtomicInteger();
        try {
            robot.mouseMove(250, 350);  // Outside the frame

            frame = new Frame("TrackingAreaLeakOnResizeTest");
            frame.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    mouseEntered.release();
                }
            });
            frame.addComponentListener(new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    reshapes.incrementAndGet();
                }
            });
            frame.setBounds(300, 200, 500, 300);
            frame.setVisible(true);
            robot.waitForIdle();
            Thread.sleep(1000);

            System.out.println("os.version=" + System.getProperty("os.version")
                    + " java.runtime.version=" + System.getProperty("java.runtime.version"));
            int before = frameViewTrackingAreas();
            int reshapesBefore = reshapes.get();

            for (int n = 0; n < ITERATIONS; n++) {
                measureMouseEnter(robot, n);
                for (int i = 0; i < RESIZES; i++) {
                    frame.setSize(500 + 5 * (i % 2), 300);
                    Thread.sleep(1);
                }
            }
            measureMouseEnter(robot, ITERATIONS);

            int after = frameViewTrackingAreas();
            int resized = reshapes.get() - reshapesBefore;
            int leaked = after - before;
            double ratio = resized == 0 ? 0 : (double) leaked / resized;
            System.out.printf("reshapes=%d frameViewTrackingAreas: before=%d after=%d delta=%d (%.1f%% of reshapes)%n",
                    resized, before, after, leaked, 100 * ratio);

            if (resized < ITERATIONS * RESIZES / 10) {
                throw new RuntimeException("Only " + resized + " COMPONENT_RESIZED events for "
                        + ITERATIONS * RESIZES + " setSize calls; the frame was not resized, the result is meaningless");
            }
            if (ratio > MAX_LEAK_RATIO) {
                throw new RuntimeException(String.format(
                        "NSTrackingAreas leaked on resize: frame view had %d tracking areas before and %d after"
                                + " %d reshapes (+%d, %.1f%% of reshapes, allowed %.0f%%)",
                        before, after, resized, leaked, 100 * ratio, 100 * MAX_LEAK_RATIO));
            }
        } finally {
            if (frame != null) {
                frame.dispose();
            }
        }
    }

    /**
     * measureMouseEnter from the reporter's reproducer. Differences: before measuring, it waits until
     * the EDT and the AppKit thread have processed all queued resizes, so the latency is not inflated
     * by that backlog, and it drops stale MOUSE_ENTERED permits. It prints the frame view's tracking
     * area count next to the latency. The latency is printed for diagnostics only and not asserted;
     * a MOUSE_ENTERED that never arrives fails the test.
     */
    private static void measureMouseEnter(Robot robot, int iteration) throws Throwable {
        robot.waitForIdle();
        CThreading.executeOnAppKit(() -> null);  // drain blocks queued on the AppKit thread
        int areas = frameViewTrackingAreas();
        mouseEntered.drainPermits();

        long start = System.nanoTime();
        robot.mouseMove(500, 350);  // Inside the frame
        boolean entered = mouseEntered.tryAcquire(ENTER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.println("[" + iteration + "] " + (entered ? "Mouse entered after " : "Mouse did not enter within ")
                + ms + " ms (frame view tracking areas: " + areas + ")");
        if (!entered) {
            Rectangle b = frame.getBounds();
            throw new RuntimeException("MOUSE_ENTERED was not delivered within " + ENTER_TIMEOUT_MS
                    + " ms after moving the pointer to (500,350) inside the frame " + b + " (iteration "
                    + iteration + ")");
        }

        robot.mouseMove(250, 350);  // Outside the frame
        Thread.sleep(1000);
    }

    /** Returns {@code [[[[nsWindow contentView] superview] trackingAreas] count]}, read on the AppKit thread. */
    private static int frameViewTrackingAreas() throws Throwable {
        LWWindowPeer peer = AWTAccessor.getComponentAccessor().getPeer(frame);
        CPlatformWindow platformWindow = (CPlatformWindow) peer.getPlatformWindow();
        long nsWindow = platformWindow.getWindowHandle();
        if (nsWindow == 0) {
            throw new RuntimeException("NSWindow pointer is 0");
        }
        long count = CThreading.executeOnAppKit(() -> {
            long contentView = send(nsWindow, "contentView");
            long frameView = send(contentView, "superview");
            long areas = send(frameView, "trackingAreas");
            return send(areas, "count");
        });
        return (int) count;
    }

    private static long send(long receiver, String selector) {
        if (receiver == 0) {
            throw new RuntimeException("nil receiver for -" + selector);
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sel = (MemorySegment) SEL_REGISTER_NAME.invokeExact(arena.allocateFrom(selector));
            return (long) MSG_SEND.invokeExact(receiver, sel);
        } catch (Throwable t) {
            throw new RuntimeException("objc_msgSend -" + selector + " failed", t);
        }
    }
}
