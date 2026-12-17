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
 * @summary Leave invokehandle entries unresolved for SYSTEM classes.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTInvokeHandle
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
public class PathClassLoaderAOTInvokeHandle {
    static final String INVOKE_EXACT = "poc/mh/Holder java/lang/invoke/MethodHandle.invokeExact:(Ljava/lang/String;)I";
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "invokehandle-app");
        if (!CompilerUtils.compile(src, Path.of("mh-classes"), "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("mh-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, Path.of("mh-classes"));
        classPath = pclJar + File.pathSeparator + appJar;
        String cache = Path.of("mh.aot").toAbsolutePath().toString();

        System.out.println("CASE: training resolves the invokehandle entry; the preimage reverts it");
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=mh.aotconfig",
                     "-Xlog:aot+resolve=trace:file=training-resolve.log", "poc.mh.MhApp"))
            .shouldHaveExitValue(0).shouldContain("INVOKE_RESULT 4").shouldContain("MH_APP_COMPLETED");
        String training = Files.readString(Path.of("training-resolve.log"));
        check(training.contains("reverted method CP entry [  7]: " + INVOKE_EXACT), "invokehandle entry reverted in the preimage");
        check(training.contains("archived method CP entry [  1]: poc/mh/Holder java/lang/Object.<init>:()V"), "Object.<init> entry kept");

        System.out.println("CASE: the assembly neither archives nor re-resolves it (set classes are not loaded at assembly)");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=mh.aotconfig", "-XX:AOTCache=" + cache,
                     "-Xlog:aot+link=info,aot+resolve=trace:file=assembly-resolve.log"))
            .shouldHaveExitValue(0).shouldNotContain("A fatal error has been detected");
        String assembly = Files.readString(Path.of("assembly-resolve.log"));
        check(assembly.contains("Archiving CP entries for poc/mh/Holder"), "Holder is archived with CP entries");
        // builtin JDK classes may archive invokehandle entries (their appendix is in the archived heap); Holder may not
        check(assembly.lines().noneMatch(l -> l.contains("poc/mh/Holder java/lang/invoke/MethodHandle.invokeExact")
                                              || l.contains("poc.mh.Holder -> java.lang.invoke.MethodHandle.invokeExact")),
              "no invokehandle entry of Holder at assembly");

        System.out.println("CASE: replay: only Object.<init> is resolved before use, the call works");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache, "-Xlog:aot=info", "poc.mh.MhApp"))
            .shouldHaveExitValue(0)
            .shouldContain("Bound 2 AOT-linked class(es) in the custom system class loader")
            .shouldContain("HOLDER_RESOLVED_BEFORE_USE methods=1")
            .shouldContain("INVOKE_RESULT 4")
            .shouldNotContain("INVOKE_FAILED")
            .shouldContain("MH_APP_COMPLETED");
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-XX:+AOTAllowCustomSystemClassLoader", "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=com.intellij.util.lang.PathClassLoader",
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new RuntimeException("Unexpected: " + what);
        }
    }
}
