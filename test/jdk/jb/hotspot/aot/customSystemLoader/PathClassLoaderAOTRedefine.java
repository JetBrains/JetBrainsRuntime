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
 * @summary Refresh archived references when a class is redefined before a dependent SYSTEM class is installed.
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=900 PathClassLoaderAOTRedefine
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
public class PathClassLoaderAOTRedefine {
    static String classPath;
    static String cache;
    static String lib;
    static String v2;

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
        Path v2Classes = Path.of("redef-v2-classes");
        if (!CompilerUtils.compile(src.resolve("redef-v2"), v2Classes, "-cp", appClasses.toString())) {
            throw new RuntimeException("Compilation of the redefined classes failed");
        }
        v2 = v2Classes.toAbsolutePath().toString();
        lib = Path.of(System.getProperty("test.nativepath"), System.mapLibraryName("LazyRedefine")).toAbsolutePath().toString();
        classPath = pclJar + File.pathSeparator + appJar;
        cache = Path.of("redef.aot").toAbsolutePath().toString();

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=redef.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=redef.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);
        List<String> off = List.of("-XX:AOTMode=off");
        List<String> lazy = List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache);

        System.out.println("CASE: Base.id() redefined after Base is installed, before Sub, Sub2 and Mid are");
        for (List<String> mode : List.of(off, lazy)) {
            OutputAnalyzer o = redef(mode, "base")
                .shouldContain("BASE base2")
                .shouldContain("SUB sub:base2")       // Sub.id(): archived invokespecial entry to Base.id
                .shouldContain("SUB2 base2")          // Sub2: inherited id() through its vtable
                .shouldContain("MID sub:base2");
            if (mode == lazy) {
                o.shouldContain("BEFORE Sub alive=0 state=0x0 Sub2 alive=0 state=0x0 Mid alive=0 state=0x0")
                 .shouldContain("OLD Sub 0x0 Sub2 0x0 Mid 0x0")
                 .shouldContain("custom poc.lazy.Sub adjusted for earlier class redefinitions");
            }
        }

        System.out.println("CASE: Iface (default method) redefined before Sub2 is installed: itable and default methods");
        for (List<String> mode : List.of(off, lazy)) {
            OutputAnalyzer o = redef(mode, "iface").shouldContain("SUB2_TAG iface2");
            if (mode == lazy) {
                o.shouldContain("OLD Sub2 0x0");
            }
        }

        System.out.println("CASE: java.lang.Object retransformed before Mid and its archived array classes are installed");
        for (List<String> mode : List.of(off, lazy)) {
            OutputAnalyzer o = redef(mode, "object").shouldContain("RETRANSFORM Object 0").shouldContain("ARRAY [[Lpoc.lazy.Mid;");
            if (mode == lazy) {
                o.shouldContain("OLD Mid 0x0");
            }
        }

        // Redefinitions at safepoints while an install is at different points (on the CLD list from the restore on):
        // in the restore before the mirror, restored before the define, in the dictionary before READY.
        String[][] points = {
            {"before-define", "Install of poc.lazy.Sub paused before the define",
             "PAUSED Sub cldList=true mirror=true loaded=false dictionary=false hierarchy=false"},
            {"after-insert", "Install of poc.lazy.Sub paused after the dictionary insert",
             "PAUSED Sub cldList=true mirror=true loaded=true dictionary=true hierarchy=true"},
        };
        for (String[] p : points) {
            System.out.println("CASE: Base redefined at the safepoint while the install of Sub is paused " + p[0]);
            List<String> options = new ArrayList<>(lazy);
            options.add("-Djdk.test.aot.restorePause=poc.lazy.Sub:" + p[0]);
            redef(options, "during")
                .shouldContain(p[1])
                .shouldContain(p[2])
                .shouldContain("SUB_REQUEST class class poc.lazy.Sub")
                .shouldContain("SUB sub:base2")
                .shouldContain("OLD Sub 0x0");
        }
    }

    // Every run ends with another redefinition: VM_RedefineClasses then checks all classes on the CLD lists for old or
    // obsolete methods (CheckClass; always on debug builds, with this log also on product builds).
    static OutputAnalyzer redef(List<String> mode, String variant) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-Xlog:aot=info,aot+link=debug",
                               "-Xlog:redefine+class+obsolete+metadata=trace:file=redefine-" + variant + ".log",
                               "poc.lazy.LazyApp", "redef", lib, variant, v2));
        return java(options).shouldHaveExitValue(0)
                            .shouldContain("REDEFINE_AGAIN Base 0")
                            .shouldContain("LAZY_APP_COMPLETED redef");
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
