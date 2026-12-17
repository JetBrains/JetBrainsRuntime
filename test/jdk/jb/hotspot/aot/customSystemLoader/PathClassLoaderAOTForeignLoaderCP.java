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
 * @summary Keep the ordinary CDS constant-pool policy for classes from other custom loaders.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTForeignLoaderCP
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTForeignLoaderCP {
    static final String RESULT = "FOREIGN 3:6:3:shared loader=java.net.URLClassLoader";
    // klass and field entries of the foreign class, archived or reverted, without the CP index
    static final Pattern ENTRY = Pattern.compile("(archived|reverted) (klass|field) +CP entry \\[ *\\d+\\]: (poc/foreign/Holder .*)$");
    static String classPath;
    static String foreignJar;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "foreign-cp-app");
        Path appClasses = Path.of("fcp-classes");
        if (!CompilerUtils.compile(src.resolve("src"), appClasses, "-cp", pclJar.toString())) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("fcp-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, appClasses);
        if (!CompilerUtils.compile(src.resolve("foreign"), Path.of("foreign-classes"), "-cp", appClasses.toString())) {
            throw new RuntimeException("Compilation of the foreign classes failed");
        }
        foreignJar = Path.of("foreign.jar").toAbsolutePath().toString();
        JarUtils.createJarFile(Path.of(foreignJar), Path.of("foreign-classes"));
        classPath = pclJar + File.pathSeparator + appJar;

        System.out.println("CASE: assembly with the SYSTEM set");
        OutputAnalyzer linked = build("linked", true, true);
        linked.shouldContain("] custom poc.fcp.Shared prelinked");
        System.out.println("CASE: assembly without the custom system loader linking (upstream policy)");
        OutputAnalyzer upstream = build("upstream", false, false);
        upstream.shouldNotContain("] custom poc.fcp.Shared");

        TreeSet<String> withSet = entries(linked), withoutSet = entries(upstream);
        System.out.println("foreign entries with the set:    " + withSet);
        System.out.println("foreign entries without the set: " + withoutSet);
        for (String expected : List.of("archived klass poc/foreign/Holder unreg => poc/foreign/Base unreg",
                                       "archived field poc/foreign/Holder => poc/foreign/Holder.count:I",
                                       "archived field poc/foreign/Holder => poc/foreign/Holder.width:I")) {
            if (!withoutSet.contains(expected)) {
                throw new RuntimeException("upstream assembly: missing '" + expected + "' in " + withoutSet);
            }
        }
        if (!withSet.equals(withoutSet)) {
            throw new RuntimeException("entries of the foreign class differ from the upstream policy: " + withSet
                                       + " vs " + withoutSet);
        }

        System.out.println("CASE: training with the SYSTEM set, assembly without the linking (the set is declined)");
        OutputAnalyzer declined = build("declined", true, false);
        declined.shouldNotContain("] custom poc.fcp.Shared")
                // entries the training kept for the set are not archived for a class that is not linked
                .shouldMatch("reverted klass +CP entry \\[ *\\d+\\]: poc/fcp/Main unreg => java/net/URLClassLoader\\R")
                .shouldNotMatch("archived klass +CP entry \\[ *\\d+\\]: poc/fcp/\\S+ unreg => .*\\(not supertype\\)")
                .shouldNotMatch("archived field +CP entry \\[ *\\d+\\]: poc/fcp/");
        if (!entries(declined).equals(withoutSet)) {
            throw new RuntimeException("entries of the foreign class differ from the upstream policy: " + entries(declined)
                                       + " vs " + withoutSet);
        }

        for (String name : List.of("linked", "upstream", "declined")) {
            System.out.println("CASE: run with the cache of the " + name + " assembly");
            java(List.of(name.equals("linked") ? "-XX:+AOTLinkCustomSystemLoaderClasses" : "-XX:-AOTLinkCustomSystemLoaderClasses",
                         "-XX:AOTMode=on", "-XX:AOTCache=" + name + ".aot", "poc.fcp.Main", foreignJar))
                .shouldHaveExitValue(0).shouldContain(RESULT).shouldContain("FCP_COMPLETED shared");
        }
    }

    static OutputAnalyzer build(String name, boolean linkAtTraining, boolean link) throws Exception {
        String flag = link ? "-XX:+AOTLinkCustomSystemLoaderClasses" : "-XX:-AOTLinkCustomSystemLoaderClasses";
        java(List.of(linkAtTraining ? "-XX:+AOTLinkCustomSystemLoaderClasses" : "-XX:-AOTLinkCustomSystemLoaderClasses",
                     "-XX:AOTMode=record", "-XX:AOTConfiguration=" + name + ".aotconfig", "poc.fcp.Main", foreignJar))
            .shouldHaveExitValue(0).shouldContain(RESULT).shouldContain("FCP_COMPLETED shared");
        return java(List.of(flag, "-Xlog:aot+resolve=trace", "-Xlog:aot+link=info", "-XX:AOTMode=create",
                            "-XX:AOTConfiguration=" + name + ".aotconfig", "-XX:AOTCache=" + name + ".aot"))
            .shouldHaveExitValue(0).shouldContain("Archiving CP entries for poc/foreign/Holder");
    }

    static TreeSet<String> entries(OutputAnalyzer out) {
        TreeSet<String> result = new TreeSet<>();
        for (String line : out.getStdout().split("\\R")) {
            Matcher m = ENTRY.matcher(line.strip());
            if (m.find()) {
                result.add(m.group(1) + " " + m.group(2) + " " + m.group(3));
            }
        }
        return result;
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-XX:+AOTAllowCustomSystemClassLoader",
            "-Djava.system.class.loader=com.intellij.util.lang.PathClassLoader",
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }
}
