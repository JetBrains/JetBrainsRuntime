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
 * @summary Handle archived profiles that reference SYSTEM classes when binding is declined.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.compiler2.enabled
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 *      jdk.test.whitebox.parser.DiagnosticCommand jdk.test.whitebox.parser.DiagnosticCommand$DiagnosticArgumentType
 * @run main/othervm/timeout=900 PathClassLoaderAOTTrainingDataDecline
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

/*
 * The builtin method ArrayList.forEach is trained with a Consumer from the SYSTEM set (poc.td.Adder).
 * The final AOT cache then holds, for builtin data:
 *   - the archived MethodData of ArrayList.forEach, whose receiver row at the Consumer.accept call
 *     points to the archived Adder (rows of classes that are not initialized are kept by
 *     MethodData::clean_method_data);
 *   - the CompileTrainingData of ArrayList.forEach with an init dependency on Adder's KlassTrainingData
 *     (holder cleared at the assembly: "[SYM]"), and the KlassTrainingData of Consumer whose compile
 *     dependencies include the CompileTrainingData of Adder.accept ("[SYM].accept").
 * When the set is declined, the archived Adder is never restored (init state "allocated", no class
 * loader data) and an ordinary Adder is defined from the JAR. The test checks that the archived profile
 * is installed and compiled by C2, that GC cleans it after a class unloading, and that the TrainingData
 * replay walks the dependencies to Adder.accept, also with AOTCompileEagerly.
 */
public class PathClassLoaderAOTTrainingDataDecline {
    static final String LOADER = "com.intellij.util.lang.PathClassLoader";
    static final String DECLINE = "-Didea.aot.class.loader.registration=false";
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
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=td.aotconfig", "-XX:AOTCache=" + cache,
                     "-Xlog:aot+link=info"))
            .shouldHaveExitValue(0)
            .shouldContain("wrote 2 class(es) for category custom");

        System.out.println("CASE: control, the SYSTEM set is published");
        OutputAnalyzer published = replay(cache, "on", List.of(), "run");
        published.shouldHaveExitValue(0)
                 .shouldContain("Bound 2 AOT-linked class(es) in the custom system class loader")
                 .shouldContain("poc.td.Adder source: shared objects file");
        checkArchivedProfileInstalled(published);
        if (Platform.isDebugBuild()) {
            checkAdderRows(published, 1);
        }

        System.out.println("CASE: the SYSTEM set is declined, the builtin cache stays in use");
        OutputAnalyzer declined = replay(cache, "auto", List.of(DECLINE), "unload");
        declined.shouldHaveExitValue(0)
                .shouldContain("Using AOT-linked classes: true")
                .shouldContain("Not publishing AOT-linked classes for the custom system class loader: the binding method failed")
                .shouldNotContain("Bound 2 AOT-linked class(es)")
                .shouldMatch("poc\\.td\\.Adder source: (file|jar):")
                .shouldNotContain("poc.td.Adder source: shared objects file")
                .shouldContain("SUM=148500000 ADDER_LOADER=" + LOADER)
                // builtin TrainingData that refers to the SYSTEM set
                .shouldMatch("M \\[SYM\\]\\.accept\\(Ljava/lang/Object;\\)V")
                .shouldMatch("C java/util/ArrayList\\.forEach\\(Ljava/util/function/Consumer;\\)V#\\d+L4 .*dep:\\[SYM\\]")
                // GC with a class unloading cleans the MethodData of all live classes, including the archived one
                .shouldContain("TMP_CLASS java.net.URLClassLoader")
                .shouldContain("unloading class poc.td.Adder")
                .shouldContain("GC_DONE")
                .shouldContain("APP_COMPLETED");
        checkArchivedProfileInstalled(declined);
        if (Platform.isDebugBuild()) {
            // the archived row (archived Adder, never restored) and the row of the ordinary Adder
            checkAdderRows(declined, 2);
        }

        System.out.println("CASE: declined, TrainingData replay with AOTCompileEagerly");
        OutputAnalyzer eagerCompilation = replay(cache, "auto",
            List.of(DECLINE, "-XX:+AOTCompileEagerly", "-Xlog:training=trace"), "run");
        eagerCompilation.shouldHaveExitValue(0)
             .shouldContain("Not publishing AOT-linked classes for the custom system class loader")
             // the KlassTrainingData of Consumer reaches the CompileTrainingData of Adder.accept
             .shouldMatch("CTD \\[SYM\\]\\.accept\\(Ljava/lang/Object;\\)V#\\d+L\\d")
             .shouldContain("SUM=148500000")
             .shouldContain("APP_COMPLETED");
    }

    // The MethodData of ArrayList.forEach is the archived one (address printed by AOTPrintTrainingInfo), and
    // C2 compiled the method in this run.
    static void checkArchivedProfileInstalled(OutputAnalyzer out) {
        String s = out.getStdout();
        Matcher archived = Pattern.compile("M java/util/ArrayList\\.forEach\\(Ljava/util/function/Consumer;\\)V \\S+ mc=0x[0-9a-f]+ mdo=0x([0-9a-f]+)").matcher(s);
        if (!archived.find()) {
            throw new RuntimeException("No archived MethodTrainingData with a profile for ArrayList.forEach");
        }
        Matcher installed = Pattern.compile("FOREACH_MDO=0x([0-9a-f]+)").matcher(s);
        if (!installed.find()) {
            throw new RuntimeException("FOREACH_MDO missing");
        }
        long a = Long.parseUnsignedLong(archived.group(1), 16);
        long i = Long.parseUnsignedLong(installed.group(1), 16);
        if (a != i) {
            throw new RuntimeException("ArrayList.forEach does not use the archived MethodData: archived 0x"
                                       + Long.toHexString(a) + ", installed 0x" + Long.toHexString(i));
        }
        out.shouldMatch("\\s4\\s+java\\.util\\.ArrayList::forEach");
    }

    // -XX:+PrintMethodData (debug builds): rows of poc/td/Adder at the Consumer.accept call of ArrayList.forEach.
    static void checkAdderRows(OutputAnalyzer out, int expected) {
        String s = out.getStdout();
        int start = s.indexOf("\njava.util.ArrayList::forEach(Ljava/util/function/Consumer;)V\n");
        if (start < 0) {
            throw new RuntimeException("No PrintMethodData output for ArrayList.forEach");
        }
        int call = s.indexOf("invokeinterface", start);
        int next = s.indexOf("iinc", call);
        String rows = s.substring(call, next);
        Matcher m = Pattern.compile("'poc/td/Adder'\\(").matcher(rows);
        int n = 0;
        while (m.find()) {
            n++;
        }
        if (n != expected) {
            throw new RuntimeException("Expected " + expected + " Adder row(s) at the Consumer.accept call, found " + n
                                       + ":\n" + rows);
        }
        System.out.println("ADDER_ROWS " + n + "\n" + rows);
    }

    static OutputAnalyzer replay(String cache, String mode, List<String> extra, String appMode) throws Exception {
        List<String> options = new ArrayList<>(extra);
        options.addAll(List.of("-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache,
                               "-XX:+AOTPrintTrainingInfo", "-XX:+PrintCompilation",
                               "-Xlog:aot=info,class+load=info,class+unload=info"));
        if (Platform.isDebugBuild()) {
            options.add("-XX:+PrintMethodData");
        }
        options.addAll(List.of("poc.td.Main", appMode));
        return java(options).shouldNotContain("A fatal error has been detected");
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
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }
}
