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
 * @summary Reject duplicate definitions after an archived SYSTEM class is installed.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTPinning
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
public class PathClassLoaderAOTPinning {
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "pin-app");
        if (!CompilerUtils.compile(src, Path.of("pin-classes"), "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("pin-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, Path.of("pin-classes"));
        classPath = pclJar + File.pathSeparator + appJar;
        String cache = Path.of("pin.aot").toAbsolutePath().toString();

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=pin.aotconfig", "poc.pin.PinApp", "training"))
            .shouldHaveExitValue(0).shouldContain("PIN_APP_COMPLETED");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=pin.aotconfig", "-XX:AOTCache=" + cache,
                     "-Xlog:aot+link=info"))
            .shouldHaveExitValue(0).shouldContain("wrote 3 class(es) for category custom");

        System.out.println("CASE: control without AOT: both classes loaded first, both definitions report a duplicate");
        java(List.of("-XX:AOTMode=off", "poc.pin.PinApp"))
            .shouldHaveExitValue(0)
            .shouldContain("INSTALLED poc.pin.Unused shared=false")
            .shouldMatch("CONSUME_CLASS_DATA java.lang.LinkageError: .*duplicate class definition.*poc.pin.Unused")
            .shouldMatch("LOOKUP_DEFINE_CLASS java.lang.LinkageError: .*duplicate class definition.*poc.pin.Unused2")
            .shouldContain("CLASS poc.pin.Unused shared=false alive=1 sameFromChild=true loaderOk=true id=Unused")
            .shouldContain("CLASS poc.pin.Unused2 shared=false alive=1 sameFromChild=true loaderOk=true id=Unused2")
            .shouldContain("PIN_APP_COMPLETED");

        System.out.println("CASE: SYSTEM set: the installed archived classes keep their names");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache, "-Xlog:aot=info", "poc.pin.PinApp"))
            .shouldHaveExitValue(0)
            .shouldContain("Bound 3 AOT-linked class(es) in the custom system class loader")
            .shouldContain("INSTALLED poc.pin.Unused shared=true")
            .shouldContain("INSTALLED poc.pin.Unused2 shared=true")
            .shouldMatch("CONSUME_CLASS_DATA java.lang.LinkageError: .*duplicate class definition.*poc.pin.Unused")
            .shouldMatch("LOOKUP_DEFINE_CLASS java.lang.LinkageError: .*duplicate class definition.*poc.pin.Unused2")
            .shouldContain("CLASS poc.pin.Unused shared=true alive=1 sameFromChild=true loaderOk=true id=Unused")
            .shouldContain("CLASS poc.pin.Unused2 shared=true alive=1 sameFromChild=true loaderOk=true id=Unused2")
            .shouldContain("PIN_APP_COMPLETED");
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
}
