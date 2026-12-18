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
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

import java.awt.Color;
import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.MouseEvent;
import java.util.function.BooleanSupplier;

import jdk.internal.misc.Unsafe;
import jtreg.SkippedException;
import sun.awt.SunToolkit;

/*
 * @test
 * @summary JBR-10978 Deterministic reproducer of the deadlock between the AWT lock and
 *          the class initialization of java.awt.event.MouseEvent on XToolkit.
 *          MouseEvent.<clinit> calls XToolkit.getNumberOfButtons(), which takes
 *          the AWT lock, while AWT-XAWT creates a MouseEvent for a crossing
 *          event with the AWT lock held (XWindow.handleXCrossingEvent).
 * @key headful
 * @requires os.family == "linux"
 * @modules java.base/jdk.internal.misc
 *          java.desktop/sun.awt
 * @library /test/lib
 * @build jtreg.SkippedException
 * @run main/othervm/timeout=60 MouseEventClassInitDeadlockTest
 */
public class MouseEventClassInitDeadlockTest {
    private static final long WAIT_MS = 10_000;

    // The protocol of com.sun.javatest.Status.exit(): jtreg takes the last
    // "STATUS:" line of stderr as the test result if the exit code matches.
    private static final String JTREG_STATUS_FAILED = "STATUS:Failed. ";
    private static final int JTREG_EXIT_FAILED = 97;

    private static volatile Window window;

    public static void main(String[] args) throws Exception {
        Toolkit tk = Toolkit.getDefaultToolkit();
        if (!"sun.awt.X11.XToolkit".equals(tk.getClass().getName())) {
            throw new SkippedException("XToolkit only, current toolkit: " + tk.getClass().getName());
        }
        if (isMouseEventInitialized()) {
            System.out.println("PASSED: MouseEvent is initialized during toolkit startup, the deadlock is impossible");
            return;
        }

        Robot robot = new Robot();
        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment()
                .getDefaultScreenDevice().getDefaultConfiguration().getBounds();

        // Keep the pointer away from the window: any mouse event dispatched
        // before the critical section would initialize MouseEvent too early.
        robot.mouseMove(screen.x + screen.width - 5, screen.y + screen.height - 5);
        robot.waitForIdle();

        EventQueue.invokeAndWait(() -> {
            // A plain Window has no separate content window, so the first
            // X event it gets for the pointer is the EnterNotify that creates
            // a MouseEvent.
            window = new Window(null);
            window.setBackground(Color.GREEN);
            window.setBounds(screen.x + 100, screen.y + 100, 200, 200);
            window.setVisible(true);
        });
        robot.waitForIdle();
        robot.delay(1000);
        robot.waitForIdle();

        if (isMouseEventInitialized()) {
            throw new SkippedException("MouseEvent was initialized during the test setup");
        }

        Point inside = new Point(screen.x + 200, screen.y + 200);
        Thread xawt = findThread("AWT-XAWT");
        Thread initThread = new Thread(MouseEventClassInitDeadlockTest::initMouseEvent, "MouseEvent-clinit");
        initThread.setDaemon(true);

        SunToolkit.awtLock();
        try {
            // XWarpPointer + XSync: the EnterNotify for the window is now in
            // the Xlib event queue, but AWT-XAWT cannot read it without the lock.
            robot.mouseMove(inside.x, inside.y);

            // 1. AWT-XAWT queues on the AWT lock first...
            waitFor(() -> isWaitingForAwtLock(xawt), "AWT-XAWT to block on the AWT lock");

            // 2. ...then MouseEvent.<clinit> starts, holds the class
            //    initialization lock and queues on the AWT lock behind AWT-XAWT.
            initThread.start();
            waitFor(() -> !initThread.isAlive() || isWaitingForAwtLock(initThread),
                    "MouseEvent.<clinit> to block on the AWT lock");
        } finally {
            // 3. The lock is handed to AWT-XAWT (the first queued waiter), which
            //    dispatches the EnterNotify and calls new MouseEvent(...) under it.
            SunToolkit.awtUnlock();
        }

        initThread.join(WAIT_MS);
        if (initThread.isAlive()) {
            dump(initThread);
            dump(xawt);
            failAndHalt("FAILED: deadlock between the AWT lock and MouseEvent class initialization");
        }

        EventQueue.invokeAndWait(window::dispose);
        System.out.println("PASSED: no deadlock");
    }

    /**
     * Prints the message and makes it the jtreg test result, then terminates
     * the VM without running the shutdown hooks. Neither an exception nor
     * System.exit() works after the deadlock: the XToolkit shutdown hook needs
     * the AWT lock, which AWT-XAWT holds forever, so the VM would never exit.
     */
    private static void failAndHalt(String message) {
        System.out.flush();
        System.err.println(message);
        System.err.println(JTREG_STATUS_FAILED + message);
        System.err.flush();
        Runtime.getRuntime().halt(JTREG_EXIT_FAILED);
    }

    private static void initMouseEvent() {
        try {
            Class.forName("java.awt.event.MouseEvent", true,
                          MouseEventClassInitDeadlockTest.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    private static boolean isMouseEventInitialized() {
        // MouseEvent.class does not trigger initialization
        return !Unsafe.getUnsafe().shouldBeInitialized(MouseEvent.class);
    }

    private static boolean isWaitingForAwtLock(Thread t) {
        if (t.getState() != Thread.State.WAITING) {
            return false;
        }
        for (StackTraceElement e : t.getStackTrace()) {
            if ("sun.awt.SunToolkit".equals(e.getClassName()) && "awtLock".equals(e.getMethodName())) {
                return true;
            }
        }
        return false;
    }

    private static void waitFor(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new RuntimeException("Timed out waiting for " + what);
            }
            Thread.sleep(10);
        }
    }

    private static Thread findThread(String name) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> name.equals(t.getName()))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Thread not found: " + name));
    }

    private static void dump(Thread t) {
        System.err.println("\"" + t.getName() + "\" " + t.getState());
        for (StackTraceElement e : t.getStackTrace()) {
            System.err.println("\tat " + e);
        }
    }
}
