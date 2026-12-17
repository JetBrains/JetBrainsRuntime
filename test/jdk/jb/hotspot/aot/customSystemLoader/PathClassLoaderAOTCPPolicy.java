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
 * @summary Keep SYSTEM class CP entries only for the class itself, its supertypes, and eligible builtin classes.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=900 PathClassLoaderAOTCPPolicy
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTCPPolicy {
    static final Pattern COUNTS = Pattern.compile("(BEFORE|AFTER)_USE fields=(-?\\d+) methods=(-?\\d+)");
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "cp-app");
        if (!CompilerUtils.compile(src, Path.of("cp-classes"), "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("cp-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, Path.of("cp-classes"));
        classPath = pclJar + File.pathSeparator + appJar;

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=cp.aotconfig", "poc.cp.CpApp"))
            .shouldHaveExitValue(0).shouldContain("RESULT 1115");

        System.out.println("CASE: assembly");
        String cache = assemble("cp", List.of());
        String log = Files.readString(Path.of("cp-resolve.log"));
        // the entries of Holder to Other (a set class that is not a supertype) are not archived
        check(log.contains("archived method CP entry"), "member entries archived");
        check(!holderLine(log, "archived method", "poc/cp/Other.value"), "Other.value entry not archived");
        check(!holderLine(log, "archived klass", "poc/cp/Other"), "Other class entry not archived");
        // kept: supertype, self and builtin targets
        for (String kept : new String[] {"poc/cp/Base.<init>", "poc/cp/Holder.baseCall", "poc/cp/Holder.self",
                                         "java/lang/String.length"}) {
            check(holderLine(log, "archived method", kept), "keeps " + kept);
        }

        System.out.println("CASE: replay");
        OutputAnalyzer out = replay(cache, "on", List.of())
            .shouldContain("Bound 4 AOT-linked class(es) in the custom system class loader");
        // fields/methods resolved before and after use: {fields before, methods before, fields after, methods after}
        int[] counts = counts(out);
        System.out.println("COUNTS " + java.util.Arrays.toString(counts));
        check(counts[1] == counts[3] - 1, "exactly the Other.value method entry is resolved on use");
        check(counts[0] == counts[2], "the field entry (holder Base, a supertype) is archived");
    }

    static boolean holderLine(String log, String kind, String target) {
        return log.lines().anyMatch(l -> l.contains(kind) && l.contains(": poc/cp/Holder ") && l.contains(target));
    }

    static String assemble(String name, List<String> extra) throws Exception {
        String cache = Path.of(name + ".aot").toAbsolutePath().toString();
        List<String> options = new ArrayList<>(extra);
        options.addAll(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=cp.aotconfig", "-XX:AOTCache=" + cache,
                               "-Xlog:aot+link=info,aot+resolve=trace:file=" + name + "-resolve.log"));
        java(options).shouldHaveExitValue(0).shouldNotContain("A fatal error has been detected");
        return cache;
    }

    static OutputAnalyzer replay(String cache, String mode, List<String> extra) throws Exception {
        return replay(cache, mode, extra, true);
    }

    static OutputAnalyzer replay(String cache, String mode, List<String> extra, boolean completed) throws Exception {
        List<String> options = new ArrayList<>(extra);
        options.addAll(List.of("-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache, "-Xlog:aot=info,aot+link=debug", "poc.cp.CpApp"));
        OutputAnalyzer out = java(options);
        if (completed) {
            out.shouldHaveExitValue(0)
               .shouldContain("RESULT 1115")
               // prelink applies to the restored classes in every variant
               .shouldMatch("custom poc.cp.Holder linked: verification constraints checked now \\([0-9]+\\), bytecodes verified during assembly")
               .shouldContain("CP_APP_COMPLETED");
        }
        return out;
    }

    static int[] counts(OutputAnalyzer out) {
        int[] c = new int[4];
        Matcher m = COUNTS.matcher(out.getStdout());
        int found = 0;
        while (m.find()) {
            int base = m.group(1).equals("BEFORE") ? 0 : 2;
            c[base] = Integer.parseInt(m.group(2));
            c[base + 1] = Integer.parseInt(m.group(3));
            found++;
        }
        check(found == 2, "counts printed");
        return c;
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
