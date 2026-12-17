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
 * @summary Use archived profiles that reference SYSTEM classes after those classes are installed.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.compiler2.enabled
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 *      jdk.test.whitebox.parser.DiagnosticCommand jdk.test.whitebox.parser.DiagnosticCommand$DiagnosticArgumentType
 * @run main/othervm/timeout=900 PathClassLoaderAOTLazyTrainingData
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.Platform;
import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTLazyTrainingData {
    static final String LOADER = "com.intellij.util.lang.PathClassLoader";
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path classes = Path.of("td-classes");
        if (!CompilerUtils.compile(Path.of(System.getProperty("test.src"), "td-app"), classes)) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("td-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, classes);
        classPath = pclJar + File.pathSeparator + appJar;

        String cache = Path.of("td.aot").toAbsolutePath().toString();
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=td.aotconfig", "poc.td.Main"))
            .shouldHaveExitValue(0).shouldContain("APP_COMPLETED");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=td.aotconfig", "-XX:AOTCache=" + cache, "-Xlog:aot+link=info"))
            .shouldHaveExitValue(0)
            .shouldContain("wrote 2 class(es) for category custom");

        List<String> options = new ArrayList<>(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache, "-XX:-BackgroundCompilation",
            "-XX:+AOTPrintTrainingInfo", "-XX:+PrintCompilation", "-Xlog:aot=info,aot+load=info,class+unload=info"));
        if (Platform.isDebugBuild()) {
            options.add("-XX:+PrintMethodData");
        }
        options.add("poc.td.LazyMain");
        OutputAnalyzer out = java(options);
        out.shouldHaveExitValue(0)
           .shouldContain("Bound 2 AOT-linked class(es) in the custom system class loader")
           // C2 compiled the builtin method with the archived profile while Adder was not installed
           // by the class state: archived class not claimed (restore state 0) and init_state allocated (0)
           .shouldMatch("LAZY_TD_BEFORE adderAlive=0 queued=true compiled=true FOREACH_MDO=0x[0-9a-f]+ adderAliveAfterCompile=0 "
                        + "stateBefore=0x0 stateAfterCompile=0x0")
           .shouldMatch("\\[aot,load\\] custom poc\\.td\\.Adder$")
           // READY (2), fully initialized (init_state 4)
           .shouldContain("SUM=148500000 adderAlive=1 stateAfterUse=0x204")
           .shouldMatch("LAZY_TD_AFTER queued=true compiled=true mdo=0x[0-9a-f]+")
           .shouldContain("TMP_CLASS java.net.URLClassLoader")
           .shouldContain("unloading class poc.td.Adder")
           .shouldContain("GC_DONE SUM=163350000")
           .shouldContain("APP_COMPLETED");
        // the profile used by the first compile is the archived one
        String s = out.getStdout();
        Matcher archived = Pattern.compile("M java/util/ArrayList\\.forEach\\(Ljava/util/function/Consumer;\\)V \\S+ mc=0x[0-9a-f]+ mdo=0x([0-9a-f]+)").matcher(s);
        Matcher before = Pattern.compile("FOREACH_MDO=0x([0-9a-f]+)").matcher(s);
        if (!archived.find() || !before.find() || !archived.group(1).equals(before.group(1))) {
            throw new RuntimeException("The first compile did not use the archived MethodData of ArrayList.forEach");
        }
        if (Platform.isDebugBuild()) {
            // the archived row of Adder (now installed) is still in the profile at exit
            int start = s.indexOf("\njava.util.ArrayList::forEach(Ljava/util/function/Consumer;)V\n");
            int call = s.indexOf("invokeinterface", start);
            String rows = s.substring(call, s.indexOf("iinc", call));
            if (start < 0 || !rows.contains("'poc/td/Adder'(")) {
                throw new RuntimeException("No Adder row in the profile of ArrayList.forEach:\n" + rows);
            }
        }
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-XX:+AOTAllowCustomSystemClassLoader", "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=" + LOADER,
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }
}
