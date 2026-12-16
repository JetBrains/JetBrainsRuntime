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

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.AWTException;
import java.awt.Robot;
import java.awt.Toolkit;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * @test
 * @summary Verifies that hidden windows do not leak shared memory for wl_buffers
 * @requires os.family == "linux"
 * @key headful
 * @run main/othervm -Dsun.java2d.vulkan=false WLBufferLeak
 */
public class WLBufferLeak {
    static void runOnEDTAndWait(Runnable r) {
        try {
            SwingUtilities.invokeAndWait(r);
        } catch (InterruptedException | InvocationTargetException e) {
            throw new RuntimeException(e);
        }
    }

    static int countBuffers() {
        List<String> lines;
        try {
            lines = Files.readAllLines(new File("/proc/self/maps").toPath());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        int result = 0;
        for (String line : lines) {
            if (line.contains("/dev/shm/jwlshm-")) {
                ++result;
            }
        }
        return result;
    }

    public static void main(String[] args) throws AWTException {
        Toolkit toolkit = Toolkit.getDefaultToolkit();
        if (!toolkit.getClass().getName().equals("sun.awt.wl.WLToolkit")) {
            System.out.println("The test makes sense only for WLToolkit. Exiting...");
            return;
        }

        Robot robot = new Robot();
        List<JFrame> frames = new ArrayList<>();
        for (int i = 0; i < 5; ++i) {
            final String title = "frame " + i;
            runOnEDTAndWait(() -> {
                JFrame frame = new JFrame(title);
                frame.setSize(100, 100);
                frame.setVisible(true);
                frames.add(frame);
            });
            robot.delay(100);
        }

        robot.waitForIdle();

        if (countBuffers() == 0) {
            throw new RuntimeException("No shm buffers found after creating windows");
        }

        for (JFrame frame : frames) {
            runOnEDTAndWait(() -> {
                frame.setVisible(false);
            });
            robot.delay(100);
        }
        robot.waitForIdle();

        Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
        while (countBuffers() > 0 && Instant.now().isBefore(deadline)) {
            robot.delay(50);
        }
        if (countBuffers() > 0) {
            throw new RuntimeException("Shm buffers remaining after deadline");
        }
    }
}
