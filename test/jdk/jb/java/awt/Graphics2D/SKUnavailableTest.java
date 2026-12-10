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
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.awt.image.VolatileImage;
import java.nio.file.Files;
import java.nio.file.Path;

import jdk.test.lib.Platform;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jtreg.SkippedException;

/*
 * @test
 * @key headful
 * @summary Regression test for JBR-10654: -Dsun.java2d.skia=true on a runtime without the Skia backend (a
 *          platform it does not ship on, or a build without it) is ignored: the default pipeline renders, the
 *          process exits normally, and it prints no exception.
 * @library /test/lib
 * @run main/othervm SKUnavailableTest
 */

/*
 * The request comes from launchers and settings that cannot know whether the runtime has the
 * backend. The check runs in a child JVM, so that its whole output is seen: on Windows the backend
 * reports the missing library once, as a warning without a stack trace (SKEnvironment.loadLibrary);
 * elsewhere the property is not read at all. Where the library is there, the backend's own tests
 * cover the request, and this test skips.
 */

private static final int PROBE_SIZE = 16;

void main(String[] args) throws Exception {
    if (args.length > 0 && args[0].equals("child")) {
        child();
        return;
    }
    Path library = Path.of(System.getProperty("java.home"), Platform.isWindows() ? "bin" : "lib",
                           System.mapLibraryName("awt_skia"));
    if (Files.exists(library)) {
        throw new SkippedException("the runtime has " + library + ": the backend's tests cover the request");
    }
    OutputAnalyzer output = ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(
            "-Dsun.java2d.skia=true", "SKUnavailableTest", "child"));
    output.outputTo(System.out);
    output.errorTo(System.out);
    output.shouldHaveExitValue(0);
    output.shouldContain("rendered on ");
    // not a bare "Exception": fastdebug builds print debug lines that contain the word (macOS AppKit's logJNIException)
    output.shouldNotContain("Exception in thread");
    output.shouldNotMatch("(?m)^\\s+at ");
}

/** Renders into a volatile image of the default configuration and reads the pixels back. */
private static void child() {
    GraphicsConfiguration graphicsConfig = GraphicsEnvironment.getLocalGraphicsEnvironment()
            .getDefaultScreenDevice().getDefaultConfiguration();
    if (graphicsConfig == null) {
        throw new RuntimeException("no default configuration");
    }
    VolatileImage image = graphicsConfig.createCompatibleVolatileImage(PROBE_SIZE, PROBE_SIZE);
    BufferedImage snapshot;
    do {
        image.validate(graphicsConfig);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(Color.RED);
            graphics.fillRect(0, 0, PROBE_SIZE, PROBE_SIZE);
        } finally {
            graphics.dispose();
        }
        snapshot = image.getSnapshot();
    } while (image.contentsLost());
    int pixel = snapshot.getRGB(PROBE_SIZE / 2, PROBE_SIZE / 2) & 0xffffff;
    if (pixel != 0xff0000) {
        throw new RuntimeException("expected red, got " + Integer.toHexString(pixel));
    }
    System.out.println("rendered on " + graphicsConfig.getClass().getName());
}
