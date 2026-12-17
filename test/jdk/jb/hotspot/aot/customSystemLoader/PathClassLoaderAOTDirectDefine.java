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
 * @summary A direct definition under the name lock withdraws the archived class even when the bytes match.
 *          The ordinary parser posts ClassFileLoadHook once. Malformed bytes fail before withdrawal.
 *          A successful definition also makes archived subtypes fall back to ordinary loading.
 *          JFR reports the definition from transformed bytes.
 * @requires vm.jvmti
 * @requires vm.hasJFR
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=600 PathClassLoaderAOTDirectDefine
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.JDKToolFinder;
import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTDirectDefine {
    static String classPath;
    static String agent;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        agent = Path.of(System.getProperty("test.nativepath"), System.mapLibraryName("LateClassFileLoadHook"))
                    .toAbsolutePath().toString();
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "lazy-app");
        Path appClasses = Path.of("lazy-classes");
        if (!CompilerUtils.compile(src.resolve("src"), appClasses, "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("lazy-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, appClasses);
        Path v2 = Path.of("redef-v2-classes");
        if (!CompilerUtils.compile(src.resolve("redef-v2"), v2, "-cp", appClasses.toString())) {
            throw new RuntimeException("Compilation of Base v2 failed");
        }
        String otherBase = "file:" + v2.resolve("poc/lazy/Base.class").toAbsolutePath();
        classPath = pclJar + File.pathSeparator + appJar;
        String cache = Path.of("direct.aot").toAbsolutePath().toString();
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=direct.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=direct.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);
        List<String> lazy = List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache);
        List<String> off = List.of("-XX:AOTMode=off");
        int baseBytes = (int) Files.size(appClasses.resolve("poc/lazy/Base.class"));
        int otherBytes = (int) Files.size(v2.resolve("poc/lazy/Base.class"));

        for (List<String> mode : List.of(off, lazy)) {
            boolean aot = mode == lazy;
            String m = mode.get(0);
            System.out.println("CASE (" + m + "): the class file of Base, observing agent");
            OutputAnalyzer o = app(mode, "observe", "same").shouldContain("DIRECTHOOK class class poc.lazy.Base shared=false")
                                                           .shouldContain("SUBAFTER superOk=true shared=false");
            hooks(o, baseBytes, 1);
            if (aot) {
                o.shouldContain("alive=1 state=0x400");
            }
            System.out.println("CASE (" + m + "): the class file of Base, transforming agent");
            o = app(mode, "modify", "same").shouldContain("DIRECTHOOK class class poc.lazy.Base shared=false");
            hooks(o, baseBytes, 1);
            if (aot) {
                o.shouldContain("Withdrawn AOT-linked class poc.lazy.Base of the custom system class loader: defined from bytes under the class-loading lock of its name")
                 .shouldContain("state=0x4");
            }
            System.out.println("CASE (" + m + "): malformed bytes: ClassFormatError first");
            o = app(mode, "observe", "malformed").shouldContain("DIRECTHOOK java.lang.ClassFormatError");
            hooks(o, 16, 1);
            if (aot) {
                o.shouldContain("alive=0 state=0x0")                                // nothing installed or withdrawn
                 .shouldContain("BASEAFTER shared=false alive=1 state=0x400"); // the hook is still enabled
                hooks(o, baseBytes, 1);
            } else {
                o.shouldContain("BASEAFTER shared=false");
            }
            System.out.println("CASE (" + m + "): another valid class file of Base, under the lock: defined from it, "
                               + "one hook (lazy: the archived class is withdrawn, not installed)");
            o = app(mode, "observe", otherBase).shouldContain("DIRECTHOOK class class poc.lazy.Base shared=false")
                                               .shouldContain("SUBAFTER superOk=true shared=false");
            hooks(o, otherBytes, 1);                                                // the definition
            hooks(o, baseBytes, 0);                                                 // no install of the archived class
            if (aot) {
                o.shouldContain("Withdrawn AOT-linked class poc.lazy.Base of the custom system class loader: defined from "
                                + "bytes under the class-loading lock of its name")
                 .shouldContain("Withdrawn AOT-linked class poc.lazy.Sub of the custom system class loader: ClassFileLoadHook is enabled")
                 .shouldMatch("DIRECTHOOK class class poc.lazy.Base shared=false alive=1 state=0x4[0-9a-f]{2}\\b");
            }
        }

        System.out.println("CASE: the class from replaced bytes under a JFR recording (started by the application)");
        String recording = Path.of("direct.jfr").toAbsolutePath().toString();
        app(lazy, "modify", "same", recording).shouldContain("DIRECTHOOK class class poc.lazy.Base shared=false");
        OutputAnalyzer print = ProcessTools.executeProcess(JDKToolFinder.getJDKTool("jfr"), "print", "--events", "jdk.ClassDefine",
                                                           "direct.jfr");
        print.shouldHaveExitValue(0).shouldContain("poc.lazy.Base");
    }

    static void hooks(OutputAnalyzer out, int bytes, int expected) {
        long n = out.getStdout().lines().filter(l -> l.equals("CFLH poc/lazy/Base " + bytes + " bytes")).count();
        if (n != expected) {
            throw new RuntimeException("expected " + expected + " hook(s) of Base with " + bytes + " bytes, got " + n);
        }
    }

    static OutputAnalyzer app(List<String> mode, String option, String... what) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", "directhook", "none", agent, option));
        options.addAll(List.of(what));
        return java(options).shouldHaveExitValue(0).shouldContain("AGENT_ATTACHED " + option)
                            .shouldContain("LAZY_APP_COMPLETED directhook");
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
