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
 * @summary A failed SYSTEM installation withdraws the class, cleans up metadata, and retries from bytes.
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=900 PathClassLoaderAOTRestoreRetry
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
public class PathClassLoaderAOTRestoreRetry {
    static String classPath;
    static String cache;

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
        cache = Path.of("retry.aot").toAbsolutePath().toString();

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=retry.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=retry.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);

        retry("poc.lazy.Leaf", 0, "claim", false)
            .shouldContain("FIRST java.lang.InternalError: injected install failure")
            .shouldContain("STATE_BETWEEN class=0x400")
            .shouldContain("RETRY class class poc.lazy.Leaf")
            .shouldContain("RETRY_SHARED false");

        retry("poc.lazy.Mid", 0, "before-define", true)
            .shouldContain("FIRST java.lang.OutOfMemoryError")
            .shouldContain("STATE_BETWEEN class=0x400")
            .shouldContain("removed from the class loader data")
            .shouldContain("GC_BETWEEN done")
            .shouldContain("CLEANUP cldList=false mirror=false loaded=false dictionary=false hierarchy=false")
            .shouldContain("RETRY class class poc.lazy.Mid")
            .shouldContain("RETRY_SHARED false")
            .shouldContain("USE ");

        retry("poc.lazy.Base", 2, "before-define", false)
            .shouldContain("RESULT java.lang.OutOfMemoryError")
            .shouldContain("RESULT class class poc.lazy.Base")
            .shouldContain("STATE_BETWEEN class=0x400")
            .shouldContain("RETRY_SHARED false");

        String agent = "-agentpath:" + Path.of(System.getProperty("test.nativepath"),
                                               System.mapLibraryName("AddClassAsyncException")) + "=Lpoc/lazy/Leaf;";
        for (String mode : List.of("off", "on")) {
            List<String> options = new ArrayList<>(List.of("-XX:AOTMode=" + mode, agent));
            if (mode.equals("on")) {
                options.add("-XX:AOTCache=" + cache);
            }
            options.addAll(List.of("poc.lazy.LazyApp", "asyncwithdraw"));
            OutputAnalyzer out = java(options).shouldHaveExitValue(0)
                .shouldContain("ASYNC_STOP_THREAD Lpoc/lazy/Leaf; err=0")
                .shouldContain("FIRST java.lang.InternalError: asynchronous (JVMTI StopThread)")
                .shouldContain("RETRY class class poc.lazy.Leaf shared=false");
            if (mode.equals("on")) {
                out.shouldContain("CLEANUP cldList=false mirror=false loaded=false dictionary=false hierarchy=false");
            }
        }
    }

    static OutputAnalyzer retry(String cls, int waiters, String failure, boolean gc) throws Exception {
        List<String> options = new ArrayList<>(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache, "-Xlog:aot=info"));
        if (failure.equals("claim")) {
            // LazyApp and ChildFirst are installed before Leaf.
            options.add("-Djdk.test.aot.injectInstallFailureAtClaim=3");
        } else {
            options.add("-Djdk.test.aot.injectFailureBeforeDefine=" + cls);
        }
        if (waiters > 0) {
            options.add("-Djdk.test.aot.restorePause=" + cls + ":before-define");
        }
        if (gc && Platform.isDebugBuild()) {
            options.addAll(List.of("-XX:+VerifyBeforeGC", "-XX:+VerifyAfterGC"));
        }
        options.addAll(List.of("poc.lazy.LazyApp", "retry", cls, Integer.toString(waiters), gc ? "gc" : "nogc"));
        return java(options).shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED retry");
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
