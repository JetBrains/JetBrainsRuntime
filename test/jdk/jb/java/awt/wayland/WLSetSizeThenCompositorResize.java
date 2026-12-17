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
 * @summary JBR-10929: after JFrame.setSize() on a visible frame, the frame must still accept
 *          sizes chosen by the compositor (as in an interactive resize)
 * @requires os.family == "linux"
 * @library /test/lib
 * @key headful
 * @run main/timeout=120 WLSetSizeThenCompositorResize
 */

import jtreg.SkippedException;

import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.Dimension;
import java.awt.Robot;
import java.awt.Toolkit;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An interactive (drag) resize cannot be performed from a test, but the compositor can be asked to resize
 * the window through its own control interface, which results in the same xdg_toplevel.configure with
 * a size the compositor chose. Supported: niri ({@code niri msg}), sway ({@code swaymsg}) and KWin
 * (a KWin script loaded over D-Bus). With any other compositor the test is skipped (jtreg.SkippedException).
 * <ol>
 * <li>Control: the compositor widens the freshly shown frame; the frame must follow, otherwise the
 *     compositor resize does not work in this environment and the test is skipped.</li>
 * <li>{@code setSize()} on the visible frame.</li>
 * <li>The compositor widens the frame again: the frame must follow. With JBR-10929 the configure
 *     is ignored because the app-requested resize is still considered pending.</li>
 * </ol>
 */
public class WLSetSizeThenCompositorResize {
    private static final String TITLE = "WLSetSizeThenCompositorResize " + ProcessHandle.current().pid();
    private static final Dimension APP_SIZE = new Dimension(420, 330);
    private static final int TOLERANCE = 60;   // KWin sets the frame geometry, which includes server-side decorations
    private static final long TIMEOUT_MS = 5000;

    interface Resizer {
        String name();
        /** Asks the compositor to make the window {@code width} logical pixels wide. */
        void setWidth(int width, Dimension current) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        String tk = Toolkit.getDefaultToolkit().getClass().getName();
        if (!tk.equals("sun.awt.wl.WLToolkit")) {
            throw new SkippedException("toolkit is " + tk + ", not WLToolkit");
        }
        Resizer resizer = findResizer();
        if (resizer == null) {
            throw new SkippedException("no supported compositor control interface (niri, sway, KWin) found");
        }
        System.out.println("Compositor control: " + resizer.name());

        AtomicReference<Throwable> edtFailure = new AtomicReference<>();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            if (SwingUtilities.isEventDispatchThread()) edtFailure.compareAndSet(null, e);
            e.printStackTrace();
        });

        Robot robot = new Robot();
        AtomicReference<JFrame> ref = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            JFrame f = new JFrame(TITLE);
            f.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
            f.add(new JButton("JBR-10929"));
            f.setSize(300, 250);
            f.setVisible(true);
            ref.set(f);
        });
        JFrame frame = ref.get();
        try {
            settle(robot);
            Dimension shown = size(frame);
            System.out.println("shown: " + shown);

            // 1. Control: a compositor-chosen size is applied to a fresh frame
            // (tiling compositors may have made the frame as wide as the output: then shrink it instead)
            int controlWidth = shown.width > 800 ? shown.width - 300 : shown.width + 200;
            resizer.setWidth(controlWidth, shown);
            if (!waitFor(robot, () -> Math.abs(size(frame).width - controlWidth) <= TOLERANCE)) {
                throw new SkippedException("the compositor resize had no effect even without a prior setSize() ("
                        + size(frame) + ", asked for width " + controlWidth + ")");
            }
            settle(robot);
            System.out.println("control resize by the compositor: " + size(frame));

            // 2. App-requested resize of the visible frame
            SwingUtilities.invokeAndWait(() -> frame.setSize(APP_SIZE));
            settle(robot);
            Dimension afterSetSize = size(frame);
            System.out.println("after setSize(" + APP_SIZE.width + "x" + APP_SIZE.height + "): " + afterSetSize);

            // 3. A compositor-chosen size after setSize()
            int width = afterSetSize.width + 300;
            resizer.setWidth(width, afterSetSize);
            boolean ok = waitFor(robot, () -> Math.abs(size(frame).width - width) <= TOLERANCE);
            Dimension result = size(frame);
            System.out.println("resize by the compositor after setSize(): " + result + " (asked for width " + width + ")");
            if (!ok) {
                throw new RuntimeException("After setSize() the frame ignores the size chosen by the compositor: "
                        + "it stays " + result.width + "x" + result.height + ", the compositor asked for width " + width);
            }
        } finally {
            SwingUtilities.invokeAndWait(frame::dispose);
        }
        if (edtFailure.get() != null) {
            throw new RuntimeException("Exception on EDT", edtFailure.get());
        }
        System.out.println("Test PASSED");
    }

    // ------------------------------------------------------------------ compositor control

    // jtreg passes WAYLAND_DISPLAY, DBUS_SESSION_BUS_ADDRESS and XDG_* to the test, but not NIRI_SOCKET/SWAYSOCK:
    // when those are missing, the IPC socket is looked up in XDG_RUNTIME_DIR and passed to the tool explicitly.
    private static final Map<String, String> toolEnv = new HashMap<>();

    private static String ipcSocket(String envName, String prefix) {
        String v = System.getenv(envName);
        if (v != null) return v;
        String dir = System.getenv("XDG_RUNTIME_DIR");
        File[] socks = dir == null ? null : new File(dir).listFiles((d, n) -> n.startsWith(prefix) && n.endsWith(".sock"));
        return socks != null && socks.length == 1 ? socks[0].getPath() : null;
    }

    private static Resizer findResizer() {
        String niriSocket = ipcSocket("NIRI_SOCKET", "niri.");
        if (niriSocket != null && onPath("niri")) {
            toolEnv.put("NIRI_SOCKET", niriSocket);
            return new Resizer() {
                public String name() { return "niri (" + niriSocket + ")"; }
                public void setWidth(int width, Dimension current) throws Exception {
                    String id = niriWindowId();
                    exec("niri", "msg", "action", "set-window-width", "--id", id, String.valueOf(width));
                }
            };
        }
        String swaySocket = ipcSocket("SWAYSOCK", "sway-ipc.");
        if (swaySocket != null && onPath("swaymsg")) {
            toolEnv.put("SWAYSOCK", swaySocket);
            return new Resizer() {
                public String name() { return "sway (" + swaySocket + ")"; }
                public void setWidth(int width, Dimension current) throws Exception {
                    exec("swaymsg", "[title=\"" + TITLE + "\"] floating enable, resize set width " + width + " px");
                }
            };
        }
        String desktop = String.valueOf(System.getenv("XDG_CURRENT_DESKTOP")).toUpperCase();
        if (desktop.contains("KDE") && onPath("dbus-send")) {
            return new Resizer() {
                public String name() { return "KWin (scripting over D-Bus)"; }
                public void setWidth(int width, Dimension current) throws Exception {
                    kwinSetWidth(width);
                }
            };
        }
        return null;
    }

    private static String niriWindowId() throws Exception {
        String json = exec("niri", "msg", "--json", "windows");
        // [{"id":2,"title":"...",...},...]
        for (String obj : json.split("\\},\\s*\\{")) {
            if (obj.contains("\"title\":\"" + TITLE + "\"")) {
                Matcher m = Pattern.compile("\"id\":(\\d+)").matcher(obj);
                if (m.find()) return m.group(1);
            }
        }
        throw new RuntimeException("niri does not list a window titled '" + TITLE + "': " + json);
    }

    private static void kwinSetWidth(int width) throws Exception {
        String js = "for (const w of (workspace.windowList ? workspace.windowList() : workspace.clientList())) {\n"
                + "  if (w.caption === " + jsString(TITLE) + ") {\n"
                + "    const g = w.frameGeometry;\n"
                + "    w.frameGeometry = {x: g.x, y: g.y, width: " + width + ", height: g.height};\n"
                + "  }\n"
                + "}\n";
        Path script = Files.createTempFile("jbr10929-", ".js");
        Files.writeString(script, js);
        String name = "jbr10929-" + System.nanoTime();
        String out = exec("dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/Scripting",
                "org.kde.kwin.Scripting.loadScript", "string:" + script, "string:" + name);
        Matcher m = Pattern.compile("int32 (-?\\d+)").matcher(out);
        if (!m.find() || m.group(1).startsWith("-")) {
            throw new RuntimeException("KWin did not load the script: " + out);
        }
        String id = m.group(1);
        String path = "/Scripting/Script" + id;
        try {
            exec("dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", path, "org.kde.kwin.Script.run");
        } catch (RuntimeException e) {   // Plasma 5 object path
            exec("dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/" + id, "org.kde.kwin.Script.run");
        }
        Thread.sleep(300);
        exec("dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/Scripting",
                "org.kde.kwin.Scripting.unloadScript", "string:" + name);
        Files.deleteIfExists(script);
    }

    private static String jsString(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static boolean onPath(String cmd) {
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String dir : path.split(File.pathSeparator)) {
            if (new File(dir, cmd).canExecute()) return true;
        }
        return false;
    }

    private static String exec(String... cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(toolEnv);
        Process p = pb.start();
        if (!p.waitFor(20, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new RuntimeException("Timed out: " + String.join(" ", cmd));
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        List<String> shown = new ArrayList<>(List.of(cmd));
        System.out.println("$ " + String.join(" ", shown) + (out.isBlank() ? "" : "\n" + out.strip()));
        if (p.exitValue() != 0) {
            throw new RuntimeException("Command failed (" + p.exitValue() + "): " + String.join(" ", cmd) + "\n" + out);
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static Dimension size(JFrame f) {
        return onEdt(f::getSize);
    }

    private static void settle(Robot robot) {
        robot.waitForIdle();
        robot.delay(1000);
        robot.waitForIdle();
    }

    private static boolean waitFor(Robot robot, Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (!condition.get()) {
            if (System.currentTimeMillis() > deadline) return false;
            robot.delay(100);
        }
        robot.waitForIdle();
        return true;
    }

    private static <T> T onEdt(Supplier<T> s) {
        if (SwingUtilities.isEventDispatchThread()) return s.get();
        AtomicReference<T> r = new AtomicReference<>();
        try {
            SwingUtilities.invokeAndWait(() -> r.set(s.get()));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return r.get();
    }
}
