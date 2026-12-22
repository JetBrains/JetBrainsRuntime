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
import java.awt.event.InputEvent;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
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
 *          NSWindow frame view. On macOS 26+ every -[NSWindow setMinSize:]/-setMaxSize: issued after a size change makes
 *          AppKit add a new tracking area (-[NSWindow _updateRoundedCornersUnifiedTrackingArea])
 *          without removing the previous one; AWT re-sends unchanged min/max constraints on every
 *          reshape, so each resize leaks one area and MOUSE_ENTERED/EXITED dispatch slows down.
 * @requires os.family == "mac"
 * @key headful
 * @modules java.desktop/sun.awt
 *          java.desktop/sun.lwawt
 *          java.desktop/sun.lwawt.macosx
 * @run main/othervm --enable-native-access=ALL-UNNAMED TrackingAreaLeakOnResizeTest
 */
public class TrackingAreaLeakOnResizeTest {
    /** Drag steps; each step moves the bottom-right corner, i.e. resizes the window once. */
    private static final int STEPS = 120;
    /** Minimum number of COMPONENT_RESIZED events for the drag to count as a real live resize. */
    private static final int MIN_RESIZES = STEPS / 4;
    /** Fixed allowance for areas AppKit adds/removes around the start and end of a live resize. */
    private static final int ALLOWED_EXTRA = 10;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup OBJC =
            SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global());
    private static final MethodHandle SEL_REGISTER_NAME = LINKER.downcallHandle(
            OBJC.find("sel_registerName").orElseThrow(), FunctionDescriptor.of(ADDRESS, ADDRESS));
    // id objc_msgSend(id self, SEL op) -- used only for selectors returning an object or NSUInteger
    private static final MethodHandle MSG_SEND = LINKER.downcallHandle(
            OBJC.find("objc_msgSend").orElseThrow(), FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, ADDRESS));

    private static Frame frame;

    public static void main(String[] args) throws Throwable {
        Robot robot = new Robot();
        AtomicInteger resized = new AtomicInteger();
        try {
            frame = new Frame("TrackingAreaLeakOnResizeTest");
            frame.addComponentListener(new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    resized.incrementAndGet();
                }
            });
            frame.setBounds(300, 200, 500, 300);
            frame.setVisible(true);
            robot.waitForIdle();
            robot.delay(1000);

            int before = frameViewTrackingAreas();
            int resizedBefore = resized.get();

            // Resize the way a user does: drag the bottom-right corner (live resize).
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
            robot.delay(1000);
            robot.waitForIdle();

            int after = frameViewTrackingAreas();
            int resizes = resized.get() - resizedBefore;
            int leaked = after - before;
            System.out.println("os.version=" + System.getProperty("os.version")
                    + " resizes=" + resizes + " frameViewTrackingAreas: before=" + before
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
