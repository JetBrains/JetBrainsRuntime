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
 * @summary JBR-10798: Default CDS and dynamic AOT layers must preserve custom system loader compatibility
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.default.archive.available
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @run main/native CustomSystemLoaderDefaultArchive
 * @run main/native CustomSystemLoaderDefaultArchive compact
 */

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import jdk.test.lib.Utils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class CustomSystemLoaderDefaultArchive {
    private static boolean compact;
    private static final String PREFIX = "CustomSystemLoaderDefaultArchive";
    private static final String A = PREFIX + "$LoaderA";
    private static final String B = PREFIX + "$LoaderB";
    private static final String APP = PREFIX + "$App";
    private static final String DYNAMIC_MISMATCH =
        "AOT-linked dynamic archive requires an AOT-linked base archive when a custom system class loader is specified";

    public static void main(String[] args) throws Exception {
        compact = args.length == 1 && args[0].equals("compact");
        ClassFileInstaller.writeJar("default-probe.jar", PREFIX, A, B, APP, PREFIX + "$Late");
        for (String loader : new String[] {A, B, null}) {
            System.out.println("CASE: default archive, loader=" + loader);
            check(run(loader, "-Xshare:on"));
        }
        for (boolean linked : new boolean[] {false, true}) {
            String archive = Path.of("classic-" + linked + "-" + compact + ".jsa").toAbsolutePath().toString();
            System.out.println("CASE: classic dump, linking=" + linked);
            run(A, "-Xshare:dump", "-XX:SharedArchiveFile=" + archive,
                "-XX:" + (linked ? "+" : "-") + "AOTClassLinking").shouldHaveExitValue(0);
            for (String loader : new String[] {A, B, null}) {
                System.out.println("CASE: classic runtime, linking=" + linked + ", loader=" + loader);
                OutputAnalyzer out = run(loader, "-Xshare:on", "-XX:SharedArchiveFile=" + archive);
                if (linked && !A.equals(loader)) {
                    out.shouldHaveExitValue(1)
                        .shouldContain("Mismatched values for property java.system.class.loader")
                        .shouldNotContain("PROBE_COMPLETED");
                    run(loader, "-Xshare:auto", "-XX:SharedArchiveFile=" + archive)
                        .shouldHaveExitValue(0)
                        .shouldContain("Mismatched values for property java.system.class.loader")
                        .shouldContain("PROBE_COMPLETED")
                        .shouldContain("MAIN_DEFINITIONS=1")
                        .shouldNotContain("Using AOT-linked classes: true")
                        .shouldNotContain("A fatal error has been detected");
                } else {
                    check(out).shouldContain("Using AOT-linked classes: " + linked);
                }
            }
        }
        String customTop = Path.of("custom-top-" + compact + ".jsa").toAbsolutePath().toString();
        System.out.println("CASE: custom-loader dynamic dump over default base must remain metadata-only");
        check(run(A, "-Xshare:on", "-XX:+AOTClassLinking", "-XX:ArchiveClassesAtExit=" + customTop));
        for (String loader : new String[] {A, B, null}) {
            System.out.println("CASE: metadata dynamic use, loader=" + loader);
            check(run(loader, "-Xshare:on", "-XX:SharedArchiveFile=" + customTop))
                .shouldContain("Using AOT-linked classes: false");
        }
        String legacyTop = Path.of("legacy-custom-top-" + compact + ".jsa").toAbsolutePath().toString();
        System.out.println("CASE: metadata dynamic dump with custom loader and opt-in disabled");
        run(A, "-XX:-AOTAllowCustomSystemClassLoader", "-XX:-AOTClassLinking",
            "-Xshare:on", "-XX:ArchiveClassesAtExit=" + legacyTop)
            .shouldHaveExitValue(0)
            .shouldContain("PROBE_COMPLETED")
            .shouldContain("MAIN_DEFINITIONS=1");
        if (!Files.isRegularFile(Path.of(legacyTop)) || Files.size(Path.of(legacyTop)) == 0) {
            throw new AssertionError("Legacy dynamic dump did not create an archive");
        }
        System.out.println("CASE: legacy metadata archive with opt-in still disabled");
        run(A, "-XX:-AOTAllowCustomSystemClassLoader", "-Xshare:on", "-XX:SharedArchiveFile=" + legacyTop)
            .shouldHaveExitValue(0)
            .shouldContain("PROBE_COMPLETED")
            .shouldContain("MAIN_DEFINITIONS=1")
            .shouldNotContain("A fatal error has been detected");
        for (String loader : new String[] {A, B, null}) {
            System.out.println("CASE: legacy metadata archive with opt-in enabled, loader=" + loader);
            run(loader, "-Xshare:on", "-XX:SharedArchiveFile=" + legacyTop)
                .shouldHaveExitValue(1)
                .shouldContain("AOTAllowCustomSystemClassLoader=false, but the current value is true")
                .shouldNotContain("PROBE_COMPLETED")
                .shouldNotContain("A fatal error has been detected");
            run(loader, "-Xshare:auto", "-XX:SharedArchiveFile=" + legacyTop)
                .shouldHaveExitValue(0)
                .shouldContain("AOTAllowCustomSystemClassLoader=false, but the current value is true")
                .shouldContain("PROBE_COMPLETED")
                .shouldContain("MAIN_DEFINITIONS=1")
                .shouldNotContain("A fatal error has been detected");
        }

        String builtinTop = Path.of("builtin-top-" + compact + ".jsa").toAbsolutePath().toString();
        System.out.println("CASE: builtin-loader dynamic dump over default base");
        check(run(null, "-Xshare:on", "-XX:+AOTClassLinking", "-XX:ArchiveClassesAtExit=" + builtinTop));
        check(run(null, "-Xshare:on", "-XX:SharedArchiveFile=" + builtinTop))
            .shouldContain("Using AOT-linked classes: true");
        for (String loader : new String[] {A, B}) {
            System.out.println("CASE: AOT-linked dynamic layer cannot acquire custom loader=" + loader);
            run(loader, "-Xshare:on", "-XX:SharedArchiveFile=" + builtinTop)
                .shouldContain(DYNAMIC_MISMATCH)
                .shouldNotContain("PROBE_COMPLETED")
                .shouldHaveExitValue(1);
            System.out.println("CASE: incompatible dynamic layer, automatic fallback, loader=" + loader);
            run(loader, "-Xshare:auto", "-XX:SharedArchiveFile=" + builtinTop)
                .shouldHaveExitValue(0)
                .shouldContain(DYNAMIC_MISMATCH)
                .shouldContain("PROBE_COMPLETED")
                .shouldContain("MAIN_DEFINITIONS=1")
                .shouldNotContain("Using AOT-linked classes: true")
                .shouldNotContain("WARNING in native method")
                .shouldNotContain("A fatal error has been detected");
        }

        String oneStep = Path.of("one-step-" + compact + ".aot").toAbsolutePath().toString();
        System.out.println("CASE: single-command AOTCacheOutput with custom system loader");
        run(A, "-XX:AOTCacheOutput=" + oneStep)
            .shouldHaveExitValue(0).shouldContain("PROBE_COMPLETED").shouldContain("MAIN_DEFINITIONS=1")
            .shouldNotContain("A fatal error has been detected");
        if (!Files.isRegularFile(Path.of(oneStep)) || Files.size(Path.of(oneStep)) == 0) {
            throw new AssertionError("Single-command workflow did not create a cache");
        }
        check(run(A, "-XX:AOTMode=on", "-XX:AOTCache=" + oneStep))
            .shouldContain("Using AOT-linked classes: true");

        String config = Path.of("normal-loader-" + compact + ".aotconfig").toAbsolutePath().toString();
        Path rejected = Path.of("normal-loader-without-optin-" + compact + ".aot").toAbsolutePath();
        System.out.println("CASE: record normal loader for assembly without opt-in");
        run(A, "-XX:AOTMode=record", "-XX:AOTConfiguration=" + config)
            .shouldHaveExitValue(0).shouldContain("PROBE_COMPLETED").shouldContain("MAIN_DEFINITIONS=1");
        System.out.println("CASE: assembly without opt-in with a normal loader");
        run(A, "-XX:AOTMode=create", "-XX:AOTConfiguration=" + config,
            "-XX:AOTCache=" + rejected, "-XX:-AOTAllowCustomSystemClassLoader")
            .shouldHaveExitValue(1)
            .shouldContain("AOTAllowCustomSystemClassLoader=true, but the current value is false")
            .shouldNotContain("LOADER_CREATED=")
            .shouldNotContain("PROBE_COMPLETED")
            .shouldNotContain("A fatal error has been detected");
        if (Files.exists(rejected)) throw new AssertionError("Rejected assembly created a cache");

        String offConfig = Path.of("training-off-" + compact + ".aotconfig").toAbsolutePath().toString();
        String onCache = Path.of("training-off-assembly-on-" + compact + ".aot").toAbsolutePath().toString();
        System.out.println("CASE: self-defining system loader, training without opt-in");
        run(A, "-XX:-AOTAllowCustomSystemClassLoader", "-XX:AOTMode=record",
            "-XX:AOTConfiguration=" + offConfig)
            .shouldHaveExitValue(0)
            .shouldContain("PROBE_COMPLETED")
            .shouldContain("MAIN_DEFINITIONS=1");
        System.out.println("CASE: incompatible OFF-to-ON class classification is rejected during assembly");
        run(A, "-XX:AOTMode=create", "-XX:AOTConfiguration=" + offConfig, "-XX:AOTCache=" + onCache)
            .shouldHaveExitValue(1)
            .shouldContain("AOTAllowCustomSystemClassLoader=false, but the current value is true")
            .shouldNotContain("LOADER_CREATED=")
            .shouldNotContain("PROBE_COMPLETED")
            .shouldNotContain("A fatal error has been detected");
        if (Files.exists(Path.of(onCache))) throw new AssertionError("Rejected assembly created a cache");
    }

    private static OutputAnalyzer check(OutputAnalyzer out) {
        return out.shouldHaveExitValue(0)
            .shouldContain("PROBE_COMPLETED")
            .shouldContain("MAIN_DEFINITIONS=1")
            .shouldContain("optimized module handling: enabled")
            .shouldContain("full module graph: enabled")
            .shouldNotContain("WARNING in native method")
            .shouldNotContain("A fatal error has been detected");
    }

    private static OutputAnalyzer run(String loader, String... flags) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions",
            "-XX:+AOTAllowCustomSystemClassLoader",
            "-XX:" + (compact ? "+" : "-") + "UseCompactObjectHeaders",
            "-XX:-CreateCoredumpOnCrash", "-Xcheck:jni", "-Xlog:aot=info,cds=info",
            "-Dtest.native.lib=" + Path.of(Utils.TEST_NATIVE_PATH,
                                           System.mapLibraryName(PREFIX)).toAbsolutePath()));
        if (loader != null) options.add("-Djava.system.class.loader=" + loader);
        options.addAll(List.of(flags));
        options.addAll(List.of("-cp", ClassFileInstaller.getJarPath("default-probe.jar"), APP, "late"));
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }

    public static class LoaderA extends URLClassLoader {
        public LoaderA(ClassLoader ignored) {
            super(urls(), ClassLoader.getPlatformClassLoader());
            System.out.println("LOADER_CREATED=" + getClass().getName());
        }

        private static URL[] urls() {
            return Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(p -> {
                    try {
                        return Path.of(p).toUri().toURL();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }).toArray(URL[]::new);
        }
    }

    public static class LoaderB extends LoaderA {
        public LoaderB(ClassLoader parent) { super(parent); }
    }

    public static class App {
        private static native int countDefinitions(String name);

        public static void main(String[] args) throws Exception {
            ClassLoader system = ClassLoader.getSystemClassLoader();
            if (App.class.getClassLoader() != system ||
                Thread.currentThread().getContextClassLoader() != system) {
                throw new AssertionError("Unexpected application/system/context loader identity");
            }
            System.load(System.getProperty("test.native.lib"));
            int count = countDefinitions("LCustomSystemLoaderDefaultArchive$App;");
            System.out.println("MAIN_DEFINITIONS=" + count);
            if (count != 1) throw new AssertionError("Duplicate main: " + count);
            System.out.println("APP_LOADER=" + system.getClass().getName());
            if (args.length > 0 && args[0].equals("late")) {
                Class<?> late = Class.forName("CustomSystemLoaderDefaultArchive$Late");
                if (late.getClassLoader() != system) throw new AssertionError("Unexpected late class loader");
            }
            System.out.println("PROBE_COMPLETED");
        }
    }

    public static class Late {}
}
