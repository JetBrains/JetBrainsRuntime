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
 * @summary Require the current CP policy mark on every class before binding the SYSTEM set.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTCPMarks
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
public class PathClassLoaderAOTCPMarks {
    static final String CLEAR = "-Djdk.test.aot.clearCPRestrictedMark=";
    static final String REASON = "lazy installation requires a cache with restricted CP entries: ";
    static String classPath;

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
        java(List.of("-XX:+WhiteBoxAPI", "-XX:AOTMode=record", "-XX:AOTConfiguration=marks.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");

        System.out.println("CASE: control cache, and the injection property without WhiteBoxAPI (ignored)");
        assemble("control", List.of()).shouldNotContain("CP-restricted mark cleared");
        assemble("ignored", List.of(CLEAR + "all")).shouldNotContain("CP-restricted mark cleared");
        for (String cache : List.of("control", "ignored")) {
            replay(cache, "on").shouldHaveExitValue(0)
                .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
                .shouldContain("BASIC id=sub:base shared=true/true");
        }

        System.out.println("CASE: no class marked");
        long cleared = assemble("none", List.of("-XX:+WhiteBoxAPI", CLEAR + "all")).getStdout().lines()
            .filter(l -> l.contains("CP-restricted mark cleared")).count();
        if (cleared != 10) {
            throw new RuntimeException("expected the marks of 10 classes cleared, got " + cleared);
        }
        checkDeclined("none", "10 of 10 class(es) of the set are not marked CP-restricted (first: ");

        System.out.println("CASE: one class (poc.lazy.Base) not marked");
        assemble("one", List.of("-XX:+WhiteBoxAPI", CLEAR + "poc.lazy.Base"))
            .shouldContain("custom poc.lazy.Base: CP-restricted mark cleared (test-only injection)");
        checkDeclined("one", "1 of 10 class(es) of the set are not marked CP-restricted (first: poc.lazy.Base)");
    }

    // auto: the set is declined, the run continues with ordinary loading; on: exit with the reason
    static void checkDeclined(String cache, String detail) throws Exception {
        replay(cache, "auto").shouldHaveExitValue(0)
            .shouldContain("Not publishing AOT-linked classes for the custom system class loader: " + REASON + detail)
            .shouldNotContain("AOT-linked class(es) in the custom system class loader")
            .shouldContain("BASIC id=sub:base shared=false/false")
            .shouldContain("LAZY_APP_COMPLETED basic");
        replay(cache, "on").shouldHaveExitValue(1)
            .shouldContain("Unable to publish AOT-linked classes for the custom system class loader: " + REASON + detail)
            .shouldNotContain("LAZY_APP_COMPLETED");
    }

    static OutputAnalyzer assemble(String name, List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(extra);
        options.addAll(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=marks.aotconfig", "-XX:AOTCache=" + name + ".aot", "-Xlog:aot+link=info"));
        return java(options).shouldHaveExitValue(0).shouldContain("wrote 10 class(es) for category custom");
    }

    static OutputAnalyzer replay(String cache, String mode) throws Exception {
        return java(List.of("-XX:+WhiteBoxAPI", "-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache + ".aot",
                            "-Xlog:aot=info", "poc.lazy.LazyApp", "basic"));
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions",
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
