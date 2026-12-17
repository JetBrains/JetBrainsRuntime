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
 * @summary Exit if SYSTEM binding fails after reserving the archived class names.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @run main/othervm/timeout=600 PathClassLoaderAOTPublicationFailure
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTPublicationFailure {
    static final String LOADER = "com.intellij.util.lang.PathClassLoader";
    static final String INJECT = "-Djdk.test.aot.injectBindingFailure=define-packages";
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "package-app");
        if (!CompilerUtils.compile(src, Path.of("failure-classes"), "-cp", pclJar.toString())) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("failure-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, Path.of("failure-classes"));
        classPath = pclJar + File.pathSeparator + appJar;

        String cache = Path.of("failure.aot").toAbsolutePath().toString();
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=failure.aotconfig", "poc.pkg.a.Main"))
            .shouldHaveExitValue(0).shouldContain("APP_COMPLETED");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=failure.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);

        System.out.println("CASE: control on the same cache, WhiteBoxAPI without injection");
        replay(cache, "on", List.of("-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI")).shouldHaveExitValue(0)
            .shouldContain("Bound 5 AOT-linked class(es) in the custom system class loader")
            .shouldContain("PRELOADED_BEFORE_USE A1=false B1=false Top=false")
            .shouldContain("APP_COMPLETED")
            .shouldNotContain("Injected binding failure");

        System.out.println("CASE: the injection property without WhiteBoxAPI is ignored");
        replay(cache, "on", List.of(INJECT)).shouldHaveExitValue(0)
            .shouldContain("Bound 5 AOT-linked class(es) in the custom system class loader")
            .shouldContain("APP_COMPLETED")
            .shouldNotContain("Injected binding failure");

        for (String mode : new String[] {"auto", "on"}) {
            System.out.println("CASE: failure in define_packages after the names are pinned, AOTMode=" + mode);
            OutputAnalyzer out = replay(cache, mode, List.of("-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", INJECT));
            out.shouldHaveExitValue(1)
               .shouldContain("Binding 5 AOT-linked class(es) in the custom system class loader")
               // the names are pinned (state PUBLISHING) when the failure happens
               .shouldContain("Injected binding failure in define_packages after the first package: 5 name(s) pinned, "
                              + "state PUBLISHING")
               .shouldContain("java.lang.InternalError: injected binding failure (WhiteBoxAPI)")
               .shouldContain("Unexpected exception when loading aot-linked classes.")
               .shouldContain("Error occurred during initialization of VM")   // at the binding, in initPhase3
               // fatal: no PUBLISHED, no fallback, main never runs
               .shouldNotContain("Bound 5 AOT-linked class(es)")
               .shouldNotContain("Not publishing AOT-linked classes")
               .shouldNotContain("SYSTEM_LOADER=")
               .shouldNotContain("APP_COMPLETED")
               .shouldNotContain("A fatal error has been detected");
        }
    }

    static OutputAnalyzer replay(String cache, String mode, List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(extra);
        options.addAll(List.of("-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache, "-Xlog:aot=info", "poc.pkg.a.Main"));
        return java(options);
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
            "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=" + LOADER,
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }
}
