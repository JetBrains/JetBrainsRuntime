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
 * @summary A late ClassFileLoadHook withdraws uninstalled SYSTEM classes and runs through ordinary loading.
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=600 PathClassLoaderAOTLateJVMTI
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.Platform;
import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTLateJVMTI {
    static String classPath;
    static String cache;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        String agent = Path.of(System.getProperty("test.nativepath"), System.mapLibraryName("LateClassFileLoadHook"))
                           .toAbsolutePath().toString();
        List<String> lazy = new ArrayList<>();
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
        cache = Path.of("late-jvmti.aot").toAbsolutePath().toString();

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=late.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=late.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);

        System.out.println("CASE: ordinary loading, the hook of Leaf requests Leaf again on the same thread (reference behaviour)");
        lazy.addAll(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache));
        long leafBytes = Files.size(Path.of("lazy-classes", "poc", "lazy", "Leaf.class"));
        for (List<String> mode : List.of(List.of("-XX:AOTMode=off"), lazy)) {
            OutputAnalyzer reenter = cflh(mode, agent, "reenter")
                .shouldHaveExitValue(0)
                .shouldContain("REENTER class")
                .shouldContain("REENTER returned to the outer hook")
                .shouldMatch("CFLH_REQUEST java.lang.LinkageError: loader com.intellij.util.lang.PathClassLoader @[0-9a-f]+ "
                             + "attempted duplicate class definition for poc.lazy.Leaf");
            expectCount(reenter, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);          // outer and inner hook
            System.out.println("REENTRANCY (" + mode.get(0) + "): "
                               + reenter.getStdout().lines().filter(l -> l.startsWith("REENTER ") || l.startsWith("CFLH poc/lazy/Leaf")
                                                                         || l.startsWith("CFLH_REQUEST")).toList());
        }

        System.out.println("CASE: dependencies of a linked class: the class named by LazyApp's verification constraint "
                           + "is loaded by its link, with ordinary loading and with the prelinked lazy LazyApp");
        java(List.of("-XX:AOTMode=off", "poc.lazy.LazyApp", "vdeps"))
            .shouldHaveExitValue(0).shouldContain("VDEPS ChildFirst alive=1");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache,
                     "-Xlog:aot+link=debug", "poc.lazy.LazyApp", "vdeps"))
            .shouldHaveExitValue(0)
            .shouldMatch("custom poc.lazy.LazyApp linked: verification constraints checked now \\([0-9]+\\), bytecodes verified during assembly")
            .shouldContain("VDEPS ChildFirst alive=1 state=0x201");

        for (String option : List.of("observe", "modify")) {
            System.out.println("CASE: ordinary loading, agent " + option + ": the hook sees the class, the request succeeds");
            cflh(List.of("-XX:AOTMode=off"), agent, option)
                .shouldHaveExitValue(0)
                .shouldContain("CFLH poc/lazy/Leaf")
                .shouldContain("CFLH_REQUEST class class poc.lazy.Leaf")
                .shouldContain("LAZY_APP_COMPLETED cflh");
            System.out.println("CASE: lazy installation, agent " + option + ": one hook with the class's bytes, no crash");
            OutputAnalyzer o = cflh(lazy, agent, option)
                .shouldHaveExitValue(0)
                .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
                .shouldContain("CFLH_REQUEST class class poc.lazy.Leaf")
                .shouldContain("CFLH_USE poc.lazy.Leaf")
                .shouldContain("LAZY_APP_COMPLETED cflh");
            expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 1);
            o.shouldContain("CFLH_STATE alive=1 state=0x400")
             .shouldContain("Withdrawn AOT-linked class poc.lazy.Leaf of the custom system class loader: ClassFileLoadHook is enabled");
        }

        System.out.println("CASE: a transformed supertype (Base): Sub moves to ordinary loading (its own hook)");
        cflh(lazy, agent, "modify", "poc.lazy.Sub")
            .shouldHaveExitValue(0)
            .shouldContain("CFLH poc/lazy/Base").shouldContain("CFLH poc/lazy/Sub")
            .shouldContain("Withdrawn AOT-linked class poc.lazy.Base of the custom system class loader: ClassFileLoadHook is enabled")
            .shouldContain("Withdrawn AOT-linked class poc.lazy.Sub of the custom system class loader: ClassFileLoadHook is enabled")
            .shouldContain("CFLH_REQUEST class class poc.lazy.Sub")
            .shouldContain("CFLH_STATE alive=1 state=0x400")
            .shouldContain("CFLH_USE sub:base");
        cflh(List.of("-XX:AOTMode=off"), agent, "modify", "poc.lazy.Sub")
            .shouldHaveExitValue(0).shouldContain("CFLH poc/lazy/Base").shouldContain("CFLH poc/lazy/Sub")
            .shouldContain("CFLH_USE sub:base");

        List<String> verifyGC = Platform.isDebugBuild() ? List.of("-XX:+VerifyBeforeGC", "-XX:+VerifyAfterGC") : List.of();
        Path junk = Files.write(Path.of("junk.class"), new byte[16]).toAbsolutePath();
        for (List<String> mode : List.of(lazy, List.of("-XX:AOTMode=off"))) {
            OutputAnalyzer malformed = app(mode, "cflhfail", agent, "replace:poc/lazy/Leaf:" + junk)
                .shouldContain("FIRST java.lang.ClassFormatError")
                .shouldContain("SECOND java.lang.ClassFormatError");
            expectCount(malformed, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);
            if (mode == lazy) {
                malformed.shouldContain("STATE1 alive=0 state=0x400");
            }
        }

        System.out.println("CASE: a hook exception is delivered to the first request; retry defines from bytes");
        for (List<String> mode : List.of(lazy, List.of("-XX:AOTMode=off"))) {
            List<String> options = new ArrayList<>(mode);
            options.addAll(verifyGC);
            OutputAnalyzer o = app(options, "cflhfail", agent, "throw:poc/lazy/Leaf")
                .shouldContain("CFLH threw for poc/lazy/Leaf")
                .shouldContain("FIRST java.lang.IllegalStateException: thrown by the hook of poc/lazy/Leaf")
                .shouldContain("SECOND class class poc.lazy.Leaf")
                .shouldContain("USE poc.lazy.Leaf");
            expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);                  // one hook per attempt
            if (mode == lazy) {
                o.shouldContain("STATE1 alive=0 state=0x400")
                 .shouldContain("STATE2 alive=1 state=0x400")
                 .shouldContain("Withdrawn AOT-linked class poc.lazy.Leaf");
            }
        }

        System.out.println("CASE: a nested load defines the class before the outer hook throws");
        for (List<String> mode : List.of(lazy, List.of("-XX:AOTMode=off"))) {
            List<String> options = new ArrayList<>(mode);
            options.addAll(verifyGC);
            OutputAnalyzer o = app(options, "cflhfail", agent, "reenterthrow:poc/lazy/Leaf")
                .shouldContain("REENTER class")
                .shouldContain("FIRST java.lang.IllegalStateException: thrown by the hook of poc/lazy/Leaf")
                .shouldContain("SECOND class class poc.lazy.Leaf")
                .shouldContain("USE poc.lazy.Leaf");
            expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);                  // outer and nested
            if (mode == lazy) {
                o.shouldContain("STATE1 alive=1 state=0x400")
                 .shouldContain("STATE2 alive=1 state=0x400")
                 .shouldContain("Withdrawn AOT-linked class poc.lazy.Leaf");
            }
        }

        System.out.println("CASE: a second request while the first one is in the hook waits and gets the same class");
        OutputAnalyzer concurrent = app(lazy, "cflhconcurrent", agent, "slow")
            .shouldContain("CONCURRENT class class poc.lazy.Leaf / class class poc.lazy.Leaf same=true alive=1 state=0x400");
        expectCount(concurrent, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 1);
    }

    static void expectCount(OutputAnalyzer out, String line, int expected) {
        long n = out.getStdout().lines().filter(l -> l.equals(line)).count();
        if (n != expected) {
            throw new RuntimeException("expected " + expected + " x '" + line + "', got " + n);
        }
    }

    static OutputAnalyzer app(List<String> mode, String appMode, String agent, String option) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", appMode, "none", agent, option));
        return java(options).shouldHaveExitValue(0)
                            .shouldContain("AGENT_ATTACHED " + (option.startsWith("replace:") ? "replace"
                                                                : option.startsWith("throw:") ? "throw"
                                                                : option.startsWith("reenterthrow:") ? "reenterthrow" : option))
                            .shouldContain("LAZY_APP_COMPLETED " + appMode);
    }

    static OutputAnalyzer cflh(List<String> mode, String agent, String option, String cls) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", "cflh", "none", agent, option, cls));
        return java(options).shouldContain("AGENT_ATTACHED " + option);
    }

    static OutputAnalyzer cflh(List<String> mode, String agent, String option) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", "cflh", "none", agent, option));
        return java(options).shouldContain("AGENT_ATTACHED " + option);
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
