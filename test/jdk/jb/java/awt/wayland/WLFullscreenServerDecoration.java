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

/*
 * @test
 * @summary JBR-10930: verifies that a frame with server-side decorations (xdg-decoration) still
 *          has them after entering and leaving full screen mode
 * @requires os.family == "linux"
 * @key headful
 * @library /test/lib
 * @run main WLFullscreenServerDecoration
 */

import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.Dimension;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The decoration mode is negotiated in the Wayland protocol and is not visible to Java code
 * (a frame with server-side decorations has zero insets either way), so the test runs the
 * frame in a child JVM with {@code WAYLAND_DEBUG=client} and checks the requests that
 * the child sends:
 * <ul>
 * <li>after every exit from full screen there must be a live {@code zxdg_toplevel_decoration_v1}
 *     whose last requested mode is server-side ({@code set_mode(2)});</li>
 * <li>no {@code xdg_toplevel} may get a decoration object while it still has a live one
 *     (an {@code already_constructed} error in every version of xdg-decoration-unstable-v1);</li>
 * <li>if the client bound {@code zxdg_decoration_manager_v1} version 1, no {@code xdg_toplevel}
 *     may get a second decoration object at all: version 1 makes creating one after a buffer
 *     has been committed a client error. Version 2 allows it, so a fix that re-creates the
 *     decoration on leaving full screen is accepted with a version 2 binding;</li>
 * <li>the compositor must not report a protocol error.</li>
 * </ul>
 * The test is skipped when the toolkit is not WLToolkit, when full screen is not supported,
 * or when the frame did not get server-side decorations in the first place (for example,
 * GNOME and Weston do not offer xdg-decoration).
 */
public class WLFullscreenServerDecoration {
    private static final int CYCLES = 2;
    private static final String MARK = "WLFSSD-MARK ";
    private static final String SKIP = "WLFSSD-SKIP ";

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("child")) {
            Child.run();
        } else {
            runDriver();
        }
    }

    // ---------------------------------------------------------------- driver

    private static void runDriver() throws Exception {
        ProcessBuilder pb = ProcessTools.createTestJavaProcessBuilder(
                WLFullscreenServerDecoration.class.getName(), "child");
        pb.environment().put("WAYLAND_DEBUG", "client");
        OutputAnalyzer out = ProcessTools.executeProcess(pb);
        String err = out.getStderr();

        // Keep the protocol log out of the jtr (it is large), but print what matters.
        List<String> lines = err.lines().toList();
        lines.stream().filter(l -> l.startsWith(MARK) || l.startsWith(SKIP)
                        || DECOR_LINE.matcher(l).find() || DECOR_MANAGER_BIND.matcher(l).find()
                        || DISPLAY_ERROR.matcher(l).find())
                .forEach(l -> System.out.println("child: " + l));
        System.out.println("child stdout:\n" + out.getStdout());

        for (String l : lines) {
            if (l.startsWith(SKIP)) {
                System.out.println("Skipped: " + l.substring(SKIP.length()));
                return;
            }
        }
        for (String l : lines) {
            if (DISPLAY_ERROR.matcher(l).find()) {
                throw new RuntimeException("Wayland protocol error reported to the client: " + l);
            }
        }
        if (out.getExitValue() != 0) {
            System.out.println("child stderr (last 50 lines):");
            lines.stream().skip(Math.max(0, lines.size() - 50)).forEach(System.out::println);
            throw new RuntimeException("Child JVM exited with " + out.getExitValue());
        }
        if (lines.stream().noneMatch(l -> l.startsWith(MARK + "done"))) {
            throw new RuntimeException("Child JVM did not finish the test sequence");
        }

        if (!new ProtocolChecker().check(lines)) {
            System.out.println("Skipped: the frame was shown without server-side decorations "
                    + "(the compositor does not offer xdg-decoration, or another decoration style is selected)");
            return;
        }
        System.out.println("Test PASSED");
    }

    // e.g. "[1234.567] {Default Queue}  -> zxdg_toplevel_decoration_v1#41.set_mode(2)"
    // libwayland < 1.23 prints '@' instead of '#'.
    private static final Pattern REQUEST = Pattern.compile(
            "->\\s+(\\w+)[@#](\\d+)\\.(\\w+)\\((.*)\\)\\s*$");
    private static final Pattern NEW_ID = Pattern.compile("new id (\\w+)[@#](\\d+)");
    private static final Pattern OBJ_ARG = Pattern.compile("(\\w+)[@#](\\d+)");
    // e.g. "-> wl_registry#2.bind(23, "zxdg_decoration_manager_v1", 1, new id [unknown]#15)"
    private static final Pattern DECOR_MANAGER_BIND = Pattern.compile(
            "->\\s+wl_registry[@#]\\d+\\.bind\\(\\d+,\\s*\"zxdg_decoration_manager_v1\",\\s*(\\d+),");
    private static final Pattern DECOR_LINE = Pattern.compile(
            "->\\s+(zxdg_decoration_manager_v1|zxdg_toplevel_decoration_v1)[@#]");
    private static final Pattern DISPLAY_ERROR = Pattern.compile("wl_display[@#]1\\.error\\(");

    private static final class Decoration {
        final String name;            // e.g. "zxdg_toplevel_decoration_v1#41 (2nd)"
        final String toplevel;        // generation-qualified xdg_toplevel key
        boolean alive = true;
        String mode = "none";

        Decoration(String name, String toplevel) {
            this.name = name;
            this.toplevel = toplevel;
        }
    }

    /**
     * Replays the client's requests in order. Wayland reuses object ids after destruction,
     * so objects are keyed by "id + creation count".
     */
    private static final class ProtocolChecker {
        private final Map<String, Integer> generation = new HashMap<>();   // "iface#id" -> count
        private final Map<String, Decoration> liveDecorations = new HashMap<>();
        private final Map<String, Integer> decorationsPerToplevel = new HashMap<>();
        private final List<Decoration> allDecorations = new ArrayList<>();
        private int managerVersion = 0;   // version of the zxdg_decoration_manager_v1 binding, 0 = not bound

        private String key(String iface, String id) {
            return iface + "#" + id + "/" + generation.getOrDefault(iface + "#" + id, 0);
        }

        /** @return false if the frame did not start with server-side decorations (nothing to test) */
        boolean check(List<String> lines) {
            int windowedChecks = 0;
            for (String l : lines) {
                if (l.startsWith(MARK)) {
                    String what = l.substring(MARK.length());
                    if (what.startsWith("shown")) {
                        System.out.println("At '" + what + "': live decorations " + describe(liveDecorations.values()));
                        if (liveDecorations.values().stream().noneMatch(d -> d.mode.equals("2"))) {
                            return false;
                        }
                    } else if (what.startsWith("windowed")) {
                        verifyServerSide(what);
                        windowedChecks++;
                    }
                    continue;
                }
                Matcher b = DECOR_MANAGER_BIND.matcher(l);
                if (b.find()) {
                    managerVersion = Integer.parseInt(b.group(1));
                    System.out.println("zxdg_decoration_manager_v1 bound with version " + managerVersion);
                }
                Matcher m = REQUEST.matcher(l);
                if (!m.find()) continue;
                String iface = m.group(1), id = m.group(2), request = m.group(3), argStr = m.group(4);

                Matcher n = NEW_ID.matcher(argStr);
                if (n.find()) {
                    String newKey = n.group(1) + "#" + n.group(2);
                    generation.merge(newKey, 1, Integer::sum);
                    if (iface.equals("zxdg_decoration_manager_v1") && request.equals("get_toplevel_decoration")) {
                        String toplevel = null;
                        Matcher a = OBJ_ARG.matcher(argStr.substring(n.end()));
                        while (a.find()) {
                            if (a.group(1).equals("xdg_toplevel")) toplevel = key("xdg_toplevel", a.group(2));
                        }
                        if (managerVersion == 0) {
                            throw new RuntimeException("get_toplevel_decoration without a preceding "
                                    + "wl_registry.bind of zxdg_decoration_manager_v1 in the log: " + l.trim());
                        }
                        String tl = toplevel;
                        if (liveDecorations.values().stream().anyMatch(d -> d.toplevel != null && d.toplevel.equals(tl))) {
                            throw new RuntimeException("A decoration object was created for " + toplevel
                                    + " while it still has a live one (" + l.trim() + "); xdg-decoration-unstable-v1 "
                                    + "makes this an already_constructed error");
                        }
                        Decoration d = new Decoration(newKey + " (creation " + generation.get(newKey) + ")", toplevel);
                        liveDecorations.put(key(n.group(1), n.group(2)), d);
                        allDecorations.add(d);
                        int count = decorationsPerToplevel.merge(String.valueOf(toplevel), 1, Integer::sum);
                        if (count > 1 && managerVersion == 1) {
                            throw new RuntimeException("A second decoration object was created for " + toplevel
                                    + " (" + l.trim() + "). zxdg_decoration_manager_v1 is bound with version 1, "
                                    + "which forbids creating one for a toplevel that has already committed a buffer "
                                    + "(version 2 allows it)");
                        }
                    }
                }
                if (iface.equals("zxdg_toplevel_decoration_v1")) {
                    Decoration d = liveDecorations.get(key(iface, id));
                    if (d == null) continue;
                    switch (request) {
                        case "set_mode" -> d.mode = argStr.trim();
                        case "unset_mode" -> d.mode = "unset";
                        case "destroy" -> {
                            d.alive = false;
                            liveDecorations.remove(key(iface, id));
                        }
                        default -> { }
                    }
                }
            }
            if (windowedChecks != CYCLES) {
                throw new RuntimeException("Expected " + CYCLES + " exits from full screen, saw " + windowedChecks);
            }
            return true;
        }

        private void verifyServerSide(String phase) {
            boolean ok = liveDecorations.values().stream().anyMatch(d -> d.mode.equals("2"));
            System.out.println("At '" + phase + "': live decorations " + describe(liveDecorations.values()));
            if (!ok) {
                throw new RuntimeException("No live zxdg_toplevel_decoration_v1 in server-side mode at '" + phase
                        + "'; all decoration objects so far: " + describe(allDecorations));
            }
        }

        private static String describe(Iterable<Decoration> ds) {
            StringBuilder sb = new StringBuilder("[");
            for (Decoration d : ds) {
                if (sb.length() > 1) sb.append(", ");
                sb.append(d.name).append(" mode=").append(d.mode).append(d.alive ? "" : " destroyed");
            }
            return sb.append(']').toString();
        }
    }

    // ---------------------------------------------------------------- child

    static final class Child {
        static void run() throws Exception {
            AtomicReference<Throwable> edtFailure = new AtomicReference<>();
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                if (SwingUtilities.isEventDispatchThread()) {
                    edtFailure.compareAndSet(null, e);
                }
                e.printStackTrace();
            });

            String tk = Toolkit.getDefaultToolkit().getClass().getName();
            if (!tk.equals("sun.awt.wl.WLToolkit")) {
                skip("toolkit is " + tk + ", not WLToolkit");
                return;
            }

            Robot robot = new Robot();
            AtomicReference<JFrame> frameRef = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                JFrame frame = new JFrame("WLFullscreenServerDecoration");
                frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
                frame.add(new JButton("JBR-10930"));
                frame.setSize(300, 200);
                frame.setVisible(true);
                frameRef.set(frame);
            });
            JFrame frame = frameRef.get();
            try {
                robot.waitForIdle();
                robot.delay(1000);

                GraphicsDevice gd = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
                if (!gd.isFullScreenSupported()) {
                    skip("full screen is not supported on " + gd);
                    return;
                }
                Rectangle screen = gd.getDefaultConfiguration().getBounds();
                Dimension windowed = onEdt(frame::getSize);
                mark("shown size=" + windowed + " screen=" + screen);

                for (int i = 1; i <= CYCLES; i++) {
                    SwingUtilities.invokeAndWait(() -> gd.setFullScreenWindow(frame));
                    waitFor("full screen", robot, () -> {
                        Dimension d = onEdt(frame::getSize);
                        return d.width >= screen.width && d.height >= screen.height;
                    });
                    mark("fullscreen-" + i + " size=" + onEdt(frame::getSize));

                    SwingUtilities.invokeAndWait(() -> gd.setFullScreenWindow(null));
                    waitFor("windowed", robot, () -> {
                        Dimension d = onEdt(frame::getSize);
                        return d.width < screen.width || d.height < screen.height;
                    });
                    // Let the configure sequence settle before the driver inspects the requests.
                    robot.waitForIdle();
                    robot.delay(1000);
                    mark("windowed-" + i + " size=" + onEdt(frame::getSize));
                }
                mark("done");
            } finally {
                SwingUtilities.invokeAndWait(frame::dispose);
            }

            if (edtFailure.get() != null) {
                throw new RuntimeException("Exception on EDT", edtFailure.get());
            }
            System.exit(0);
        }

        private static void waitFor(String what, Robot robot, BooleanSupplier condition) {
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (!condition.getAsBoolean()) {
                if (System.nanoTime() > deadline) {
                    throw new RuntimeException("Timed out waiting for the frame to become " + what);
                }
                robot.delay(100);
            }
        }

        private static <T> T onEdt(java.util.function.Supplier<T> s) {
            if (SwingUtilities.isEventDispatchThread()) return s.get();
            AtomicReference<T> r = new AtomicReference<>();
            try {
                SwingUtilities.invokeAndWait(() -> r.set(s.get()));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return r.get();
        }

        private static void mark(String s) {
            System.err.println(MARK + s);
            System.err.flush();
        }

        private static void skip(String s) {
            System.err.println(SKIP + s);
            System.err.flush();
            System.exit(0);
        }
    }
}
