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

import java.awt.GraphicsConfiguration;
import java.awt.image.VolatileImage;
import java.nio.file.Files;
import java.nio.file.Path;

import jdk.test.lib.Platform;
import jtreg.SkippedException;
import sun.java2d.skia.SKEnvironment;

/*
 * @test
 * @key headful
 * @summary Regression test for JBR-10654: a run that requests Skia for every test (-Dsun.java2d.skia=true in
 *          jtreg's -javaoptions, CI's Skia arm) on a runtime with the backend renders on Skia: the backend starts
 *          and owns the default configuration's surfaces. A start that falls back to the default pipeline fails
 *          the run instead of letting its tests pass there.
 * @library /test/lib
 * @modules java.desktop/sun.java2d java.desktop/sun.java2d.skia
 * @run main/othervm SKRequestedStartTest
 */

/*
 * The run line adds nothing: the request is the run's (jtreg's -javaoptions). Without it (the default
 * arm) the test skips, and so it does on a runtime without the backend's library, where
 * SKUnavailableTest checks the fallback. Skia that does not start leaves the default pipeline
 * rendering silently, by design (a failed start must not keep the graphics environment from
 * starting), and on a machine without a GPU it does not start unless
 * -Dsun.java2d.skia.softwareAdapter=true allows the software adapter.
 */

/** The side of the volatile image that probes which pipeline owns the configuration's surfaces. */
private static final int PROBE_SIZE = 16;

void main() {
    if (!"true".equalsIgnoreCase(System.getProperty("sun.java2d.skia"))) {
        throw new SkippedException("the run does not request Skia (-Dsun.java2d.skia=true): nothing to test");
    }
    Path library = Path.of(System.getProperty("java.home"), Platform.isWindows() ? "bin" : "lib",
                           System.mapLibraryName("awt_skia"));
    if (!Files.exists(library)) {
        throw new SkippedException("the runtime has no " + library + ": SKUnavailableTest covers the request there");
    }
    GraphicsConfiguration graphicsConfig = PipelineComparison.defaultConfiguration();
    String runningOn = SKEnvironment.runningOn();
    if (runningOn == null) {
        throw new RuntimeException("Skia is requested and " + library + " is there, but Skia did not start: the run"
                + " renders on " + graphicsConfig.getClass().getName() + ", the default pipeline"
                + " (-Dsun.java2d.skia.verbose=true says why; a machine without a GPU needs"
                + " -Dsun.java2d.skia.softwareAdapter=true)");
    }
    VolatileImage probe = graphicsConfig.createCompatibleVolatileImage(PROBE_SIZE, PROBE_SIZE);
    probe.validate(graphicsConfig);
    String surface = PipelineComparison.surfaceClassName(probe);
    System.out.println("on " + runningOn + ": configuration " + graphicsConfig.getClass().getName()
            + ", surface " + surface);
    if (!surface.contains(PipelineComparison.SKIA_PACKAGE)) {
        throw new RuntimeException("Skia started on " + runningOn + ", but the default configuration renders on "
                + surface);
    }
}
