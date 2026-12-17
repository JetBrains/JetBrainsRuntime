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
 * @summary Withdraw SYSTEM classes for direct definitions without a class-loading lock.
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=600 PathClassLoaderAOTUnlockedDefine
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
public class PathClassLoaderAOTUnlockedDefine {
    static final String WITHDRAWN_BASE = "Withdrawn AOT-linked class poc.lazy.Base of the custom system class loader: "
                                         + "defined from bytes without the class-loading lock of its name";
    static final String WITHDRAWN_SUB = "Withdrawn AOT-linked class poc.lazy.Sub of the custom system class loader: "
                                        + "a supertype was withdrawn";
    static String classPath;
    static String agent;
    static String jniLib;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path natives = Path.of(System.getProperty("test.nativepath"));
        agent = natives.resolve(System.mapLibraryName("LateClassFileLoadHook")).toAbsolutePath().toString();
        jniLib = natives.resolve(System.mapLibraryName("JniDefineClass")).toAbsolutePath().toString();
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
        String cache = Path.of("unlocked.aot").toAbsolutePath().toString();
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=unlocked.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=unlocked.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);
        List<String> lazy = List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache);
        List<String> off = List.of("-XX:AOTMode=off");
        String after = "UNLOCKED_AFTER same=true baseShared=false superOk=true subShared=false sub ";

        for (String api : List.of("lookup", "jni", "classloader")) {
            for (List<String> mode : List.of(off, lazy)) {
                boolean aot = mode == lazy;
                System.out.println("CASE (" + mode.get(0) + "): " + api + ", Base not requested before");
                OutputAnalyzer o = app(mode, "unlockeddefine", api)
                    .shouldContain("UNLOCKED " + api + " class class poc.lazy.Base shared=false")
                    .shouldContain(after).shouldContain("use=sub:base");
                if (aot) {
                    o.shouldContain(WITHDRAWN_BASE).shouldContain(WITHDRAWN_SUB)
                     .shouldMatch("UNLOCKED " + api + " class class poc.lazy.Base shared=false alive=1 state=0x400")
                     .shouldMatch(after + "alive=1 state=0x400");
                } else {
                    if (aot) o.shouldContain("Withdrawn AOT-linked class poc.lazy.Base");
                }
            }
        }

        System.out.println("CASE (lazy): while another thread installs Base (claimed under its lock, paused), the "
                           + "definition is refused at once (no wait: the definer's locks are unknown); if that install "
                           + "then fails, no class is defined for the name (without the cache the definition could succeed)");
        List<String> failing = new ArrayList<>(lazy);
        failing.addAll(List.of("-Djdk.test.aot.restorePause=poc.lazy.Base:after-claim",
                               "-Djdk.test.aot.injectFailureBeforeDefine=poc.lazy.Base"));
        app(failing, "bytesfail", "classloader")
            .shouldMatch("BYTESFAIL define=java.lang.LinkageError: .*duplicate class definition for poc.lazy.Base\\. "
                         + "\\(the name belongs to an AOT-linked class of the custom system class loader\\) "
                         + "install=java.lang.OutOfMemoryError: .* alive=[0-9]+ state=0x4")
            // the refused parsed class is counted until its deallocation
            .shouldMatch("BYTESFAIL after shared=false alive=[12] state=0x400");

        for (List<String> mode : List.of(off, lazy)) {
            boolean aot = mode == lazy;
            System.out.println("CASE (" + mode.get(0) + "): the hook of the definition requests Base (nested load)");
            OutputAnalyzer o = app(mode, "unlockeddefine", "lookup", agent, "reentername:poc/lazy/Base")
                .shouldContain("AGENT_ATTACHED reenter")
                .shouldContain("REENTER class")
                .shouldMatch("UNLOCKED lookup java.lang.LinkageError: loader .* attempted duplicate class definition for poc.lazy.Base\\. "
                             + "\\(poc.lazy.Base is in unnamed module")
                .shouldContain("UNLOCKED_AFTER same=false baseShared=false superOk=true subShared=false");
            long hooks = o.getStdout().lines().filter(l -> l.startsWith("CFLH poc/lazy/Base ")).count();
            if (hooks != 2) {
                throw new RuntimeException("expected 2 hooks of Base (the definition and the nested load), got " + hooks);
            }
            if (aot) o.shouldContain("Withdrawn AOT-linked class poc.lazy.Base");
        }
    }

    static OutputAnalyzer app(List<String> mode, String appMode, String api, String... agentAndOption) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", appMode, "none", api, jniLib));
        options.addAll(List.of(agentAndOption));
        return java(options).shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED " + appMode);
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
