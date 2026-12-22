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
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.InputEvent;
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
 *          delaying mouse events. Resizing a window must not leave extra NSTrackingAreas on its
 *          NSWindow frame view. On macOS 26+ every -[NSWindow setMinSize:]/-setMaxSize: issued after
 *          a size change makes AppKit add a new tracking area
 *          (-[NSWindow _updateRoundedCornersUnifiedTrackingArea]) without removing the previous one;
 *          AWT re-sends unchanged min/max constraints on every reshape, so each resize leaks one area
 *          and MOUSE_ENTERED/EXITED delivery slows down.
 * @requires os.family == "mac"
 * @key headful
 * @modules java.desktop/sun.awt
 *          java.desktop/sun.lwawt
 *          java.desktop/sun.lwawt.macosx
 * @run main/othervm --enable-native-access=ALL-UNNAMED TrackingAreaLeakOnLiveResizeTest
 */
public class TrackingAreaLeakOnLiveResizeTest {
    /** Rounds of "measure MOUSE_ENTERED latency, then drag-resize the window". */
    private static final int ROUNDS = 5;
    /** Drag steps per round; each step moves the bottom-right corner, i.e. resizes the window once. */
    private static final int STEPS = 120;
    /** Minimum number of COMPONENT_RESIZED events for the drags to count as real live resizes. */
    private static final int MIN_RESIZES = ROUNDS * STEPS / 4;
    /** Fixed allowance for areas AppKit adds/removes around the start and end of a live resize. */
    private static final int ALLOWED_EXTRA = 10;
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
        AtomicInteger resized = new AtomicInteger();
        try {
            frame = new Frame("TrackingAreaLeakOnLiveResizeTest");
            frame.addComponentListener(new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    resized.incrementAndGet();
                }
            });
            frame.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    mouseEntered.release();
                }
            });
            frame.setBounds(300, 200, 500, 300);
            frame.setVisible(true);
            robot.waitForIdle();
            robot.delay(1000);

            System.out.println("os.version=" + System.getProperty("os.version")
                    + " java.runtime.version=" + System.getProperty("java.runtime.version"));
            int before = frameViewTrackingAreas();
            int resizedBefore = resized.get();

            for (int n = 0; n < ROUNDS; n++) {
                measureMouseEnter(robot, n);
                dragResize(robot);
            }
            measureMouseEnter(robot, ROUNDS);

            int after = frameViewTrackingAreas();
            int resizes = resized.get() - resizedBefore;
            int leaked = after - before;
            System.out.println("resizes=" + resizes + " frameViewTrackingAreas: before=" + before
                    + " after=" + after + " delta=" + leaked);

            if (resizes < MIN_RESIZES) {
                throw new RuntimeException("Dragging the window corner produced only " + resizes
                        + " COMPONENT_RESIZED events (expected >= " + MIN_RESIZES
                        + "); the live resize did not happen, the test result is meaningless");
            }
            int allowed = Math.max(ALLOWED_EXTRA, resizes / 10);
            if (leaked > allowed) {
                throw new RuntimeException("NSTrackingAreas leaked on resize: frame view had " + before
                        + " tracking areas before and " + after + " after " + resizes
                        + " resizes (+" + leaked + ", allowed +" + allowed + ")");
            }
        } finally {
            robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
            if (frame != null) {
                frame.dispose();
            }
        }
    }

    /** Resizes the frame the way a user does: drags its bottom-right corner (live resize). */
    private static void dragResize(Robot robot) {
        Rectangle b = frame.getBounds();
        int gx = b.x + b.width - 2;
        int gy = b.y + b.height - 2;
        robot.mouseMove(gx, gy);
        robot.delay(300);
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        robot.delay(200);
        for (int i = 1; i <= STEPS; i++) {
            robot.mouseMove(gx + 40 * (i % 2) + i % 7, gy + 20 * (i % 2));
            robot.delay(16);
        }
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        robot.waitForIdle();
    }

    /**
     * From the reproducer attached to JBR-10981 (SlowMouseEnterAfterResize.java): moves the pointer
     * from outside the frame to its center and reports how long MOUSE_ENTERED takes to arrive.
     * Unlike the original, the pointer is first parked outside and stale MOUSE_ENTERED permits
     * (e.g. from the drag) are dropped. The latency is printed for diagnostics only; it depends on
     * timing and is not asserted. A MOUSE_ENTERED that never arrives fails the test.
     */
    private static void measureMouseEnter(Robot robot, int iteration) throws Throwable {
        Rectangle b = frame.getBounds();
        Point outside = new Point(b.x - 50, b.y + b.height / 2);
        Point inside = new Point(b.x + b.width / 2, b.y + b.height / 2);

        robot.mouseMove(outside.x, outside.y);
        robot.waitForIdle();
        robot.delay(1000);
        mouseEntered.drainPermits();

        long start = System.nanoTime();
        robot.mouseMove(inside.x, inside.y);
        boolean entered = mouseEntered.tryAcquire(ENTER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.println("[" + iteration + "] " + (entered ? "Mouse entered after " : "Mouse did not enter within ")
                + ms + " ms (frame view tracking areas: " + frameViewTrackingAreas() + ")");
        if (!entered) {
            throw new RuntimeException("MOUSE_ENTERED was not delivered within " + ENTER_TIMEOUT_MS
                    + " ms after moving the pointer into the frame (iteration " + iteration + ")");
        }

        robot.mouseMove(outside.x, outside.y);
        robot.waitForIdle();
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
