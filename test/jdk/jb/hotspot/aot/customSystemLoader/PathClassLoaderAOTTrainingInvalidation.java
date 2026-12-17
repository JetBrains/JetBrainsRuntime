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
 * @summary Keep the loader identity stable when its training record is invalidated.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTTrainingInvalidation
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTTrainingInvalidation {
    static String classPath;
    // loader types: 1 boot, 3 app, 4 custom system loader (AOTCustomSystemLoaderLinker::LOADER_TYPE)
    static final String RECORDER_CONSTRAINT = "\\[CDS record loader constraint for class: poc.lazy.Recorder constraint_name: "
                                              + "java/lang/String loader\\[0\\]: .* loader types (4 1|1 4)\\]";

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "lazy-app");
        Path appClasses = Path.of("lazy-classes");
        if (!CompilerUtils.compile(src.resolve("src"), appClasses, "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("lazy-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, appClasses);
        classPath = pclJar + File.pathSeparator + appJar;

        System.out.println("CASE: control: the record stays valid, the constraint has the custom loader type, the set is assembled");
        record("valid", List.of())
            .shouldContain("Recorded the custom system class loader descriptor")
            .shouldNotContain("descriptor invalidated")
            .shouldMatch(RECORDER_CONSTRAINT);
        assemble("valid").shouldMatch("wrote [1-9][0-9]* class\\(es\\) for category custom");

        System.out.println("CASE: invalidated between the classification of Recorder's loader and its constraint");
        record("invalidated", List.of("-Djdk.test.aot.invalidateBeforeConstraint=poc.lazy.Recorder"))
            .shouldContain("Recorded the custom system class loader descriptor")
            .shouldContain("Custom system class loader descriptor invalidated: injected between a loader classification "
                           + "and its constraint (WhiteBoxAPI)")
            .shouldMatch(RECORDER_CONSTRAINT);                                     // still the custom loader type
        assemble("invalidated")
            .shouldContain("custom system loader: cannot AOT-link poc.lazy.Recorder: no loader descriptor was recorded during training")
            .shouldNotContain("for category custom")
            .shouldNotMatch("\\] custom poc\\.");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=invalidated.aot", "-Xlog:aot=info", "poc.lazy.LazyApp", "recordconstraint"))
            .shouldHaveExitValue(0)
            .shouldNotContain("AOT-linked class(es) in the custom system class loader")
            .shouldContain("RECORDER x! poc.lazy.Base")
            .shouldContain("LAZY_APP_COMPLETED recordconstraint");

        System.out.println("CASE: overlapping invalidations: 16 threads call setTransformer at once during training");
        for (int round = 0; round < 3; round++) {
            List<String> options = new ArrayList<>(List.of("-Xlog:aot=info", "-XX:AOTMode=record",
                "-XX:AOTConfiguration=concurrent.aotconfig", "poc.lazy.LazyApp", "concurrentmutation"));
            OutputAnalyzer concurrent = java(options).shouldHaveExitValue(0)
                .shouldContain("MUTATIONS 16 sub:base x!")
                .shouldContain("LAZY_APP_COMPLETED concurrentmutation");
            long invalidations = concurrent.getStdout().lines()
                .filter(l -> l.contains("Custom system class loader descriptor invalidated: setTransformer() after registration")).count();
            if (invalidations != 1) {
                throw new RuntimeException("expected exactly one invalidation, got " + invalidations);
            }
        }
        java(List.of("-Xlog:aot+link=info", "-XX:AOTMode=create", "-XX:AOTConfiguration=concurrent.aotconfig",
                     "-XX:AOTCache=concurrent.aot"))
            .shouldHaveExitValue(0)
            .shouldNotContain("for category custom")
            .shouldNotMatch("\\] custom poc\\.");
    }

    static OutputAnalyzer record(String name, List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(extra);
        options.addAll(List.of("-Xlog:aot=info", "-Xlog:class+loader+constraints=info", "-XX:AOTMode=record",
                               "-XX:AOTConfiguration=" + name + ".aotconfig", "poc.lazy.LazyApp", "recordconstraint"));
        return java(options).shouldHaveExitValue(0).shouldContain("RECORDER x! poc.lazy.Base")
                            .shouldContain("LAZY_APP_COMPLETED recordconstraint");
    }

    static OutputAnalyzer assemble(String name) throws Exception {
        return java(List.of("-Xlog:aot+link=info", "-XX:AOTMode=create", "-XX:AOTConfiguration=" + name + ".aotconfig",
                            "-XX:AOTCache=" + name + ".aot"))
            .shouldHaveExitValue(0);
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-XX:+AOTAllowCustomSystemClassLoader", "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=com.intellij.util.lang.PathClassLoader",
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }
}
