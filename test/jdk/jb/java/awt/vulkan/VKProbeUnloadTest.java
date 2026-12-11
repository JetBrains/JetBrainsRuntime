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
 * @summary JBR-10877: a failed Vulkan probe must not unload the driver libraries it loaded:
 *          a driver that leaves a pthread TSD destructor behind (like the WSL D3D12 runtime)
 *          then crashes the JVM when the probing thread exits
 * @requires os.family == "linux"
 * @key headful
 * @library /test/lib
 * @run main/native VKProbeUnloadTest
 */

import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

import java.awt.GraphicsEnvironment;
import java.awt.Toolkit;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The child JVM uses only the fake ICD {@code libFakeVkIcdTsd.so} (VK_DRIVER_FILES). When loaded, the fake ICD
 * registers a TSD key with a destructor and sets it for the loading thread; it reports no devices, so the probe
 * fails. The child runs the probe (toolkit initialization) on a short-lived thread and lets the thread exit:
 * if the fake ICD has been unloaded by then, glibc calls the stale destructor and the JVM crashes.
 * Skipped if no display is available or the Vulkan loader did not load the fake ICD.
 */
public class VKProbeUnloadTest {
    private static final String SURVIVED = "VKProbeUnloadTest: probe thread exited";
    private static final String LOADED = "FakeVkIcdTsd: loaded";

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("child")) {
            child();
            return;
        }
        String nativePath = System.getProperty("test.nativepath");
        File icd = nativePath == null ? null : new File(nativePath, "libFakeVkIcdTsd.so");
        if (icd == null || !icd.isFile()) {
            throw new RuntimeException("libFakeVkIcdTsd.so not found in test.nativepath=" + nativePath);
        }
        Path json = Path.of(System.getProperty("test.classes", ".")).resolve("FakeVkIcdTsd.json");
        Files.writeString(json, "{\"file_format_version\":\"1.0.1\",\"ICD\":{\"library_path\":\""
                + icd.getAbsolutePath() + "\",\"api_version\":\"1.3.0\"}}\n");

        List<String> opts = new ArrayList<>();
        opts.add("-Dsun.java2d.vulkan=True");          // enabled, verbose
        if (System.getenv("WAYLAND_DISPLAY") != null) {
            opts.add("-Dawt.toolkit.name=WLToolkit");
        } else if (System.getenv("DISPLAY") != null) {
            opts.add("-Dawt.toolkit.name=XToolkit");
            opts.add("-Dsun.java2d.vulkan.allowExperimental.XToolkit=true");
            opts.add("-Dsun.java2d.vulkan.forceOnXWayland=true");
        } else {
            System.out.println("Skipped: neither WAYLAND_DISPLAY nor DISPLAY is set");
            return;
        }
        opts.add(VKProbeUnloadTest.class.getName());
        opts.add("child");
        ProcessBuilder pb = ProcessTools.createTestJavaProcessBuilder(opts);
        pb.environment().put("VK_DRIVER_FILES", json.toString());   // Vulkan loader >= 1.3.207
        pb.environment().put("VK_ICD_FILENAMES", json.toString());  // older loaders
        pb.environment().remove("LD_PRELOAD");
        OutputAnalyzer out = ProcessTools.executeProcess(pb);
        out.outputTo(System.out);
        out.errorTo(System.out);

        if (!out.getStderr().contains(LOADED)) {
            System.out.println("Skipped: the fake ICD was not loaded (no Vulkan loader, or the probe did not run)");
            return;
        }
        if (out.getExitValue() != 0 || !out.getStdout().contains(SURVIVED)) {
            throw new RuntimeException("The JVM crashed or failed (exit code " + out.getExitValue()
                    + ") after the thread that ran the failed Vulkan probe exited: the probe unloaded"
                    + " a driver library that left a TSD destructor behind (see hs_err above)");
        }
        System.out.println("Test PASSED");
    }

    private static void child() throws Exception {
        Thread probe = new Thread(() -> {
            Toolkit tk = Toolkit.getDefaultToolkit();
            GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
            System.out.println("toolkit=" + tk.getClass().getName() + ", default GC "
                    + ge.getDefaultScreenDevice().getDefaultConfiguration().getClass().getName());
        }, "vk-probe");
        probe.start();
        probe.join();                    // the crash, if any, happens as this thread terminates
        Thread.sleep(2000);
        System.out.println(SURVIVED);
        System.exit(0);
    }
}
