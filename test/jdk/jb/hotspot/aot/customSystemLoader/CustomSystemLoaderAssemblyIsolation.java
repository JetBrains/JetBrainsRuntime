/*
 * Copyright (c) 2026, JetBrains s.r.o. All rights reserved.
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
 *
 */

/*
 * @test
 * @summary JBR-10798: Custom system loaders must initialize during training and production, but not AOT assembly
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.flagless
 * @library /test/lib
 * @build CustomSystemLoaderAssemblyIsolation
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar app.jar
 *                 CustomSystemLoaderAssemblyIsolation$Loader
 *                 CustomSystemLoaderAssemblyIsolation$App
 * @run driver CustomSystemLoaderAssemblyIsolation
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.cds.CDSAppTester;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class CustomSystemLoaderAssemblyIsolation {
    private static final String PROPERTY = "test.system.loader.phase";

    public static void main(String[] args) throws Exception {
        for (boolean trainingEnabled : new boolean[] {true, false}) {
            System.out.println("CASE: training opt-in=" + trainingEnabled + ", assembly opt-in=true");
            Tester tester = new Tester(trainingEnabled);
            if (trainingEnabled) {
                tester.runAOTAssemblyWorkflow();
                Path cache = Path.of(tester.aotCacheFile());
                if (!Files.isRegularFile(cache) || Files.size(cache) == 0) {
                    throw new RuntimeException("AOT cache was not created: " + cache);
                }
                tester.productionRun()
                    .shouldHaveExitValue(0)
                    .shouldContain("Using AOT-linked classes: true")
                    .shouldContain("LOADER_INIT_PHASE=production")
                    .shouldContain("LOADER_CONSTRUCTOR_PHASE=production")
                    .shouldContain("ISOLATION_PROBE_COMPLETED");
                tester.productionRun(new String[] {"-XX:AOTMode=off"})
                    .shouldHaveExitValue(0)
                    .shouldContain("LOADER_INIT_PHASE=production")
                    .shouldContain("LOADER_CONSTRUCTOR_PHASE=production")
                    .shouldContain("ISOLATION_PROBE_COMPLETED");
            } else {
                List<String> options = new ArrayList<>(List.of(tester.vmArgs(CDSAppTester.RunMode.TRAINING)));
                options.addAll(List.of(
                    "-XX:AOTMode=record", "-XX:AOTConfiguration=" + tester.name() + ".aotconfig",
                    "-cp", ClassFileInstaller.getJarPath("app.jar"),
                    "CustomSystemLoaderAssemblyIsolation$App"));
                OutputAnalyzer training = ProcessTools.executeProcess(
                    ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
                training.shouldHaveExitValue(0);
                tester.checkExecution(training, CDSAppTester.RunMode.TRAINING);
                checkRejectedAssembly(tester, true,
                    "AOTAllowCustomSystemClassLoader=false, but the current value is true");
            }

            System.out.println("CASE: training opt-in=" + trainingEnabled + ", assembly opt-in=false");
            checkRejectedAssembly(tester, false, trainingEnabled
                ? "AOTAllowCustomSystemClassLoader=true, but the current value is false"
                : "CUSTOM_LOADER_INITIALIZED_DURING_ASSEMBLY");
        }
    }

    private static void checkRejectedAssembly(Tester tester, boolean enabled, String diagnostic) throws Exception {
        Path rejectedCache = Path.of(tester.name() + "-assembly-" + enabled + ".aot").toAbsolutePath();
        if (Files.exists(rejectedCache)) {
            throw new RuntimeException("Output cache already exists: " + rejectedCache);
        }
        List<String> options = List.of(
            "-XX:+UnlockExperimentalVMOptions",
            "-XX:" + (enabled ? "+" : "-") + "AOTAllowCustomSystemClassLoader",
            "-Djava.system.class.loader=CustomSystemLoaderAssemblyIsolation$Loader",
            "-D" + PROPERTY + "=assembly",
            "-XX:AOTMode=create", "-XX:AOTConfiguration=" + tester.name() + ".aotconfig",
            "-XX:AOTCache=" + rejectedCache, "-Xlog:aot=info",
            "-cp", ClassFileInstaller.getJarPath("app.jar"),
            "CustomSystemLoaderAssemblyIsolation$App");
        OutputAnalyzer out = ProcessTools.executeProcess(
            ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
        out.shouldHaveExitValue(1)
           .shouldContain(diagnostic)
           .shouldNotContain("ISOLATION_PROBE_COMPLETED")
           .shouldNotContain("A fatal error has been detected");
        if (enabled != tester.trainingEnabled) {
            out.shouldNotContain("CUSTOM_LOADER_INITIALIZED_DURING_ASSEMBLY")
               .shouldNotContain("LOADER_INIT_PHASE=")
               .shouldNotContain("LOADER_CONSTRUCTOR_PHASE=");
        }
        if (Files.exists(rejectedCache)) {
            throw new RuntimeException("Rejected assembly created a cache: " + rejectedCache);
        }
    }

    public static class Loader extends ClassLoader {
        private static final String PHASE = initializePhase();

        private static String initializePhase() {
            String phase = System.getProperty(PROPERTY);
            if (phase.equals("assembly")) {
                throw new AssertionError("CUSTOM_LOADER_INITIALIZED_DURING_ASSEMBLY");
            }
            System.out.println("LOADER_INIT_PHASE=" + phase);
            return phase;
        }

        public Loader(ClassLoader parent) {
            super(parent);
            if (!PHASE.equals(System.getProperty(PROPERTY))) {
                throw new AssertionError("System loader state was retained from another phase");
            }
            System.out.println("LOADER_CONSTRUCTOR_PHASE=" + PHASE);
        }
    }

    public static class App {
        public static void main(String[] args) {
            ClassLoader loader = ClassLoader.getSystemClassLoader();
            if (!loader.getClass().getName().equals(Loader.class.getName()) ||
                App.class.getClassLoader() != loader.getParent() ||
                Thread.currentThread().getContextClassLoader() != loader) {
                throw new AssertionError("Unexpected loader identity");
            }
            System.out.println("ISOLATION_PROBE_COMPLETED");
        }
    }

    private static class Tester extends CDSAppTester {
        private final boolean trainingEnabled;

        Tester(boolean trainingEnabled) {
            super("custom-system-loader-assembly-isolation-" + trainingEnabled);
            this.trainingEnabled = trainingEnabled;
        }

        @Override
        public String classpath(RunMode mode) {
            return ClassFileInstaller.getJarPath("app.jar");
        }

        @Override
        public String[] vmArgs(RunMode mode) {
            String phase = switch (mode) {
                case TRAINING -> "training";
                case ASSEMBLY -> "assembly";
                case PRODUCTION -> "production";
                default -> throw new IllegalArgumentException("Unsupported phase: " + mode);
            };
            boolean enabled = mode != RunMode.TRAINING || trainingEnabled;
            return new String[] {"-XX:+UnlockExperimentalVMOptions",
                                 "-XX:" + (enabled ? "+" : "-") + "AOTAllowCustomSystemClassLoader",
                                 "-Djava.system.class.loader=CustomSystemLoaderAssemblyIsolation$Loader",
                                 "-D" + PROPERTY + "=" + phase,
                                 "-Xlog:aot=info"};
        }

        @Override
        public String[] appCommandLine(RunMode mode) {
            return new String[] {"CustomSystemLoaderAssemblyIsolation$App"};
        }

        @Override
        public void checkExecution(OutputAnalyzer out, RunMode mode) {
            if (mode == RunMode.TRAINING) {
                out.shouldContain("LOADER_INIT_PHASE=training")
                   .shouldContain("LOADER_CONSTRUCTOR_PHASE=training")
                   .shouldContain("ISOLATION_PROBE_COMPLETED");
            } else if (mode == RunMode.ASSEMBLY) {
                out.shouldNotContain("LOADER_INIT_PHASE=")
                   .shouldNotContain("LOADER_CONSTRUCTOR_PHASE=");
            }
        }
    }
}
