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
 * @summary A mismatch in --add-opens disables SYSTEM linking and still produces a usable cache.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTModuleMismatch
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
public class PathClassLoaderAOTModuleMismatch {
    static final String EXTRA_OPENS = "--add-opens=java.base/java.io=ALL-UNNAMED";
    static final String MISMATCH = "Mismatched values for property jdk.module.addopens";
    static final String APP = "AGENT_APP sub=sub:base sub2=iface";
    static final Pattern ENTRY =
        Pattern.compile("archived klass +CP entry \\[ *\\d+\\]: (\\S+) (\\S+) => (\\S+) (\\S+?)( \\(not supertype\\))?$");
    static String classPath;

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

        System.out.println("CASE: matching module options (reference)");
        OutputAnalyzer match = build("match", true, List.of(), List.of());
        match.shouldNotContain(MISMATCH);
        use("match", List.of(), true);

        System.out.println("CASE: --add-opens only at the training");
        OutputAnalyzer moreAtTraining = build("training-opens", true, List.of(EXTRA_OPENS), List.of());
        moreAtTraining.shouldContain(MISMATCH).shouldContain("Disabling optimized module handling");
        use("training-opens", List.of(), false);

        System.out.println("CASE: --add-opens only at the assembly");
        OutputAnalyzer moreAtAssembly = build("assembly-opens", true, List.of(), List.of(EXTRA_OPENS));
        moreAtAssembly.shouldContain(MISMATCH).shouldContain("Disabling optimized module handling");
        use("assembly-opens", List.of(EXTRA_OPENS), false);

        System.out.println("CASE: --add-opens only at the training, without the custom system loader linking (upstream)");
        OutputAnalyzer upstream = build("upstream", false, List.of(EXTRA_OPENS), List.of());
        upstream.shouldContain(MISMATCH);

        // Scope of the assembly policy for classes outside the set (AOTCustomSystemLoaderLinker::class_resolution_determinism).
        TreeSet<String> unregMismatch = entries(moreAtTraining, "unreg", null);
        TreeSet<String> unregUpstream = entries(upstream, "unreg", null);
        System.out.println("unregistered holders, mismatch: " + unregMismatch.size() + " upstream: " + unregUpstream.size());
        for (String e : unregMismatch) {
            if (e.endsWith("(not supertype)")) {
                throw new RuntimeException("a non-supertype entry of an unregistered class outside the set: " + e);
            }
        }
        if (unregMismatch.isEmpty() || !unregMismatch.equals(unregUpstream)) {
            throw new RuntimeException("unregistered entries differ from the upstream policy: " + unregMismatch + " vs " + unregUpstream);
        }
        // The training with the linking runs more code (the binding) and resolves more entries, so the sets differ;
        // what must hold is that no entry of a builtin class that the upstream assembly keeps is reverted here.
        TreeSet<String> builtinUpstream = entries(upstream, null, "unreg");
        TreeSet<String> revertedHere = reverted(moreAtTraining, "unreg");
        TreeSet<String> lost = new TreeSet<>();
        builtinUpstream.forEach(e -> { if (revertedHere.contains(target(e))) lost.add(e); });
        long kept = count(entries(moreAtTraining, null, "unreg"), true);
        System.out.println("builtin holders: upstream archived " + builtinUpstream.size() + ", reverted here " + revertedHere.size()
                           + ", not supertype kept here " + kept + ", archived upstream but reverted here " + lost);
        if (kept == 0 || !lost.isEmpty()) {
            throw new RuntimeException("entries of builtin classes reverted that the upstream assembly keeps: " + lost);
        }
        // With matching options the set keeps its entries to builtin classes and to other classes of the set.
        TreeSet<String> set = entries(match, "unreg", null);
        System.out.println("unregistered holders, matching: " + set.size() + " not supertype: " + count(set, true));
        if (count(set, true) == 0) {
            throw new RuntimeException("no non-supertype entries kept for the set: " + set);
        }
    }

    // Training with the extra options of the training, assembly with those of the assembly.
    static OutputAnalyzer build(String name, boolean link, List<String> training, List<String> assembly) throws Exception {
        List<String> linkFlag = List.of(link ? "-XX:+AOTLinkCustomSystemLoaderClasses" : "-XX:-AOTLinkCustomSystemLoaderClasses");
        List<String> record = new ArrayList<>(linkFlag);
        record.addAll(training);
        record.addAll(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=" + name + ".aotconfig", "poc.lazy.LazyApp", "training"));
        java(record).shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        List<String> create = new ArrayList<>(linkFlag);
        create.addAll(assembly);
        create.addAll(List.of("-Xlog:aot+resolve=trace", "-Xlog:aot+link=info", "-XX:AOTMode=create", "-XX:AOTConfiguration=" + name + ".aotconfig",
                              "-XX:AOTCache=" + name + ".aot"));
        return java(create).shouldHaveExitValue(0);
    }

    // The cache, with the module options of its assembly: AOTMode=on and auto.
    static void use(String name, List<String> options, boolean setUsed) throws Exception {
        for (String mode : List.of("on", "auto")) {
            List<String> run = new ArrayList<>(options);
            run.addAll(List.of("-XX:+AOTLinkCustomSystemLoaderClasses", "-XX:AOTMode=" + mode,
                               "-XX:AOTCache=" + name + ".aot", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", "agentapp"));
            OutputAnalyzer out = java(run);
            System.out.println("RUN " + name + " " + mode + " exit " + out.getExitValue());
            out.shouldHaveExitValue(0).shouldNotContain(MISMATCH).shouldContain(APP).shouldContain("LAZY_APP_COMPLETED agentapp");
            if (setUsed) {
                out.shouldContain("AOT-linked class(es) in the custom system class loader");
            } else {
                out.shouldNotContain("AOT-linked class(es) in the custom system class loader")
                   .shouldContain(APP + " alive=1 state=0xffffffff");
            }
        }
    }

    // Archived klass entries "holder kind => target kind[ (not supertype)]" whose holder kind is (or is not) the given one.
    static TreeSet<String> entries(OutputAnalyzer out, String holderKind, String notHolderKind) {
        TreeSet<String> result = new TreeSet<>();
        for (String line : out.getStdout().split("\n")) {
            Matcher m = ENTRY.matcher(line.strip());
            if (!m.find()) {
                continue;
            }
            String kind = m.group(2);
            if ((holderKind != null && !kind.equals(holderKind)) || (notHolderKind != null && kind.equals(notHolderKind))) {
                continue;
            }
            result.add(m.group(1) + " " + kind + " => " + m.group(3) + " " + m.group(4) + (m.group(5) != null ? " (not supertype)" : ""));
        }
        return result;
    }

    static final Pattern REVERTED = Pattern.compile("reverted klass +CP entry \\[ *(\\d+)\\]: (\\S+) (\\S+) => (\\S+)$");

    // Reverted klass entries "[index] holder kind => name" whose holder kind is not the given one.
    static TreeSet<String> reverted(OutputAnalyzer out, String notHolderKind) {
        TreeSet<String> result = new TreeSet<>();
        for (String line : out.getStdout().split("\n")) {
            Matcher m = REVERTED.matcher(line.strip());
            if (m.find() && !m.group(3).equals(notHolderKind)) {
                result.add(m.group(2) + " " + m.group(3) + " => " + m.group(4));
            }
        }
        return result;
    }

    // "holder kind => target" of an archived entry (without the target kind and the supertype note).
    static String target(String entry) {
        String[] parts = entry.split(" ");
        return parts[0] + " " + parts[1] + " => " + parts[3];
    }

    static long count(TreeSet<String> entries, boolean notSupertype) {
        return entries.stream().filter(e -> e.endsWith("(not supertype)") == notSupertype).count();
    }

    static List<String> baseOptions() {
        return List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-XX:+AOTAllowCustomSystemClassLoader",
            "-Djava.system.class.loader=com.intellij.util.lang.PathClassLoader",
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "-cp", classPath);
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(baseOptions());
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }
}
