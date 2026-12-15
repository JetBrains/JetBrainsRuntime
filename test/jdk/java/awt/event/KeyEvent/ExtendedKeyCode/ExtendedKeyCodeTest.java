/*
 * Copyright (c) 2011, 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.awt.AWTEvent;
import java.awt.Frame;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.KeyboardFocusManager;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.AWTEventListener;
import java.awt.event.KeyEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.awt.image.MultiResolutionImage;
import java.awt.image.RenderedImage;
import java.io.File;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/*
 * @test
 * @key headful
 * @bug 8007156 8025126
 * @summary Tests that ExtendedKeyCode is set for key events
 * @run main/othervm --enable-native-access=ALL-UNNAMED ExtendedKeyCodeTest
 */
public class ExtendedKeyCodeTest {

    private static volatile boolean setExtendedKeyCode = true;
    private static volatile int eventsCount = 0;
    private static final CountDownLatch frameFocused = new CountDownLatch(1);

    // ---- diagnostics (do not affect the test logic) ----
    private static final long START = System.nanoTime();
    private static final String TITLE1 = "ExtendedKeyCodeTest frame 1";
    private static final String TITLE2 = "ExtendedKeyCodeTest frame 2";

    private static void log(String msg) {
        System.out.printf("[%5d ms] %s%n", (System.nanoTime() - START) / 1_000_000, msg);
    }

    private static void logForeground(String when) {
        Window jw = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusedWindow();
        log(when + ": java focused window=" + (jw instanceof Frame f ? "\"" + f.getTitle() + "\"" : jw)
                + "; " + Win32.foregroundInfo());
    }

    private static final AWTEventListener eventRecorder = e -> {
        if (e instanceof KeyEvent k) {
            log("AWT " + KeyEvent.getKeyText(k.getKeyCode()) + " " + paramId(k.getID())
                    + " extKeyCode=" + k.getExtendedKeyCode() + " char=" + (int) k.getKeyChar()
                    + " source=" + sourceName(k));
        } else if (e instanceof WindowEvent w) {
            log("AWT " + paramId(w.getID()) + " source=" + sourceName(w)
                    + " opposite=" + (w.getOppositeWindow() instanceof Frame f ? "\"" + f.getTitle() + "\""
                                                                               : w.getOppositeWindow()));
        }
    };

    private static String paramId(int id) {
        return switch (id) {
            case KeyEvent.KEY_PRESSED -> "KEY_PRESSED";
            case KeyEvent.KEY_RELEASED -> "KEY_RELEASED";
            case KeyEvent.KEY_TYPED -> "KEY_TYPED";
            case WindowEvent.WINDOW_ACTIVATED -> "WINDOW_ACTIVATED";
            case WindowEvent.WINDOW_DEACTIVATED -> "WINDOW_DEACTIVATED";
            case WindowEvent.WINDOW_GAINED_FOCUS -> "WINDOW_GAINED_FOCUS";
            case WindowEvent.WINDOW_LOST_FOCUS -> "WINDOW_LOST_FOCUS";
            case WindowEvent.WINDOW_OPENED -> "WINDOW_OPENED";
            default -> "id=" + id;
        };
    }

    private static String sourceName(AWTEvent e) {
        return e.getSource() instanceof Frame f ? "\"" + f.getTitle() + "\"" : String.valueOf(e.getSource());
    }

    private static void saveScreenshots(Robot robot, String stage) {
        GraphicsDevice[] screens = GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices();
        for (int i = 0; i < screens.length; i++) {
            Rectangle bounds = screens[i].getDefaultConfiguration().getBounds();
            File file = new File("ExtendedKeyCodeTest-" + stage + "-screen" + i + ".png");
            try {
                MultiResolutionImage mri = robot.createMultiResolutionScreenCapture(bounds);
                List<Image> variants = mri.getResolutionVariants();
                // The last variant has the native (device pixel) resolution
                ImageIO.write(toRendered(variants.get(variants.size() - 1)), "png", file);
                log("screenshot of screen " + i + " " + bounds + ": " + file.getAbsolutePath());
            } catch (Exception e) {
                log("cannot save screenshot of screen " + i + ": " + e);
            }
        }
    }

    private static RenderedImage toRendered(Image img) {
        if (img instanceof RenderedImage r) {
            return r;
        }
        BufferedImage bi = new BufferedImage(img.getWidth(null), img.getHeight(null), BufferedImage.TYPE_INT_RGB);
        bi.getGraphics().drawImage(img, 0, 0, null);
        return bi;
    }

    /** Win32 foreground/focus state via the FFM API; no-op on other platforms. */
    private static final class Win32 {
        private static final int SPI_GETFOREGROUNDLOCKTIMEOUT = 0x2000;
        private static MethodHandle getForegroundWindow, getWindowThreadProcessId, getGUIThreadInfo,
                getWindowTextW, getClassNameW, systemParametersInfoW;
        private static final boolean AVAILABLE = init();

        private static boolean init() {
            if (!System.getProperty("os.name").startsWith("Windows")) {
                return false;
            }
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup user32 = SymbolLookup.libraryLookup("user32", Arena.global());
                getForegroundWindow = linker.downcallHandle(user32.find("GetForegroundWindow").orElseThrow(),
                        FunctionDescriptor.of(ADDRESS));
                getWindowThreadProcessId = linker.downcallHandle(user32.find("GetWindowThreadProcessId").orElseThrow(),
                        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
                getGUIThreadInfo = linker.downcallHandle(user32.find("GetGUIThreadInfo").orElseThrow(),
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS));
                getWindowTextW = linker.downcallHandle(user32.find("GetWindowTextW").orElseThrow(),
                        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
                getClassNameW = linker.downcallHandle(user32.find("GetClassNameW").orElseThrow(),
                        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
                systemParametersInfoW = linker.downcallHandle(user32.find("SystemParametersInfoW").orElseThrow(),
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));
                return true;
            } catch (Throwable t) {
                System.out.println("Win32 diagnostics unavailable: " + t);
                return false;
            }
        }

        static String foregroundLockTimeout() {
            if (!AVAILABLE) {
                return "n/a";
            }
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment value = arena.allocate(JAVA_INT);
                int ok = (int) systemParametersInfoW.invoke(SPI_GETFOREGROUNDLOCKTIMEOUT, 0, value, 0);
                return ok != 0 ? value.get(JAVA_INT, 0) + " ms" : "SystemParametersInfoW failed";
            } catch (Throwable t) {
                return "error " + t;
            }
        }

        static String foregroundInfo() {
            if (!AVAILABLE) {
                return "foreground: n/a";
            }
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment fg = (MemorySegment) getForegroundWindow.invoke();
                // GUITHREADINFO of the foreground thread: cbSize, flags, hwndActive, hwndFocus, ...
                long ptr = ADDRESS.byteSize();
                MemorySegment gti = arena.allocate(8 + 6 * ptr + 16, 8);
                gti.set(JAVA_INT, 0, (int) gti.byteSize());
                int ok = (int) getGUIThreadInfo.invoke(0, gti);
                String focus = ok != 0
                        ? "active=" + describe(arena, gti.get(ADDRESS, 8)) + ", focus=" + describe(arena, gti.get(ADDRESS, 8 + ptr))
                        : "GetGUIThreadInfo failed";
                return "foreground=" + describe(arena, fg) + "; foreground thread " + focus;
            } catch (Throwable t) {
                return "foreground: error " + t;
            }
        }

        private static String describe(Arena arena, MemorySegment hwnd) throws Throwable {
            if (hwnd.address() == 0) {
                return "NULL";
            }
            MemorySegment pidSeg = arena.allocate(JAVA_INT);
            int tid = (int) getWindowThreadProcessId.invoke(hwnd, pidSeg);
            long pid = Integer.toUnsignedLong(pidSeg.get(JAVA_INT, 0));
            MemorySegment buf = arena.allocate(2 * 256, 2);
            int n = (int) getWindowTextW.invoke(hwnd, buf, 256);
            String title = text(buf, n);
            n = (int) getClassNameW.invoke(hwnd, buf, 256);
            String cls = text(buf, n);
            String exe = ProcessHandle.of(pid).flatMap(h -> h.info().command()).orElse("?");
            boolean self = pid == ProcessHandle.current().pid();
            return String.format("{hwnd=0x%x pid=%d%s tid=%d exe=%s class=%s title=\"%s\"}",
                    hwnd.address(), pid, self ? " (test JVM)" : "", tid, exe, cls, title);
        }

        private static String text(MemorySegment buf, int n) {
            char[] c = new char[Math.max(0, n)];
            for (int i = 0; i < c.length; i++) {
                c[i] = (char) buf.get(java.lang.foreign.ValueLayout.JAVA_CHAR, 2L * i);
            }
            return new String(c);
        }
    }
    // ---- end of diagnostics ----

    public static void main(String[] args) throws Exception {
        log("test JVM pid=" + ProcessHandle.current().pid()
                + ", ForegroundLockTimeout=" + Win32.foregroundLockTimeout());
        logForeground("start");
        Toolkit.getDefaultToolkit().addAWTEventListener(eventRecorder,
                AWTEvent.KEY_EVENT_MASK | AWTEvent.WINDOW_EVENT_MASK | AWTEvent.WINDOW_FOCUS_EVENT_MASK);

        Robot robot = new Robot();
        robot.setAutoDelay(50);
        robot.setAutoWaitForIdle(true);

        Frame frame = new Frame(TITLE1);
        frame.setSize(300, 300);

        frame.addKeyListener(new KeyAdapter() {

            @Override
            public void keyPressed(KeyEvent e) {
                eventsCount++;
                setExtendedKeyCode = setExtendedKeyCode && (e.getExtendedKeyCode()
                        == KeyEvent.getExtendedKeyCodeForChar(e.getKeyChar()));
            }

            @Override
            public void keyReleased(KeyEvent e) {
                eventsCount++;
                setExtendedKeyCode = setExtendedKeyCode && (e.getExtendedKeyCode()
                        == KeyEvent.getExtendedKeyCodeForChar(e.getKeyChar()));
            }
        });
        frame.addWindowFocusListener(new WindowAdapter() {
            @Override
            public void windowGainedFocus(WindowEvent e) {
                frameFocused.countDown();
            }
        });

        frame.setVisible(true);
        logForeground("frame 1 shown");
        if (!frameFocused.await(5, TimeUnit.SECONDS)) {
            logForeground("frame 1 not focused after 5 s");
            saveScreenshots(robot, "frame1-not-focused");
            throw new RuntimeException("Frame was not opened");
        }

        logForeground("before press VK_D");
        robot.keyPress(KeyEvent.VK_D);
        logForeground("after press VK_D");
        robot.keyRelease(KeyEvent.VK_D);
        logForeground("after release VK_D");
        robot.waitForIdle();
        robot.delay(100);
        logForeground("frame 1 check, eventsCount=" + eventsCount + " setExtendedKeyCode=" + setExtendedKeyCode);

        boolean failed = eventsCount != 2 || !setExtendedKeyCode;
        if (failed) {
            saveScreenshots(robot, "frame1");
        }
        frame.dispose();

        if (failed) {
            throw new RuntimeException("Wrong extended key code\n" +
                    "eventsCount: " + eventsCount);
        }

        frame = new Frame(TITLE2);
        frame.setSize(300, 300);
        setExtendedKeyCode = false;

        frame.addKeyListener(new KeyAdapter() {

            @Override
            public void keyPressed(KeyEvent e) {
                setExtendedKeyCode = e.getExtendedKeyCode() == KeyEvent.VK_LEFT;
            }
        });
        CountDownLatch secondFrameFocused = new CountDownLatch(1);
        frame.addWindowFocusListener(new WindowAdapter() {
            @Override
            public void windowGainedFocus(WindowEvent e) {
                secondFrameFocused.countDown();
            }
        });

        frame.setVisible(true);
        logForeground("frame 2 shown");
        if (!secondFrameFocused.await(5, TimeUnit.SECONDS)) {
            logForeground("frame 2 not focused after 5 s");
            saveScreenshots(robot, "frame2-not-focused");
            throw new RuntimeException("Second frame was not opened");
        }

        logForeground("before press VK_LEFT");
        robot.keyPress(KeyEvent.VK_LEFT);
        logForeground("after press VK_LEFT");
        robot.keyRelease(KeyEvent.VK_LEFT);
        logForeground("after release VK_LEFT");
        robot.waitForIdle();
        robot.delay(100);
        logForeground("frame 2 check, setExtendedKeyCode=" + setExtendedKeyCode);

        failed = !setExtendedKeyCode;
        if (failed) {
            saveScreenshots(robot, "frame2");
        }
        frame.dispose();

        if (failed) {
            throw new RuntimeException("Wrong extended key code!");
        }
    }
}
