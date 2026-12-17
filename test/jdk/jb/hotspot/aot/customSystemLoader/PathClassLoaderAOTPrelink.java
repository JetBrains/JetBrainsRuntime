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
 * @summary Reuse archived vtables and itables, check verification constraints, and enforce the SYSTEM CP policy.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTPrelink
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
public class PathClassLoaderAOTPrelink {
    static final String[] PUBLISHED = {"LinkApp", "Registry", "Shape", "AbstractShape", "Rect", "Square",
                                       "Circle", "Counter", "ChildFirstLoader"};

    static Path pclJar;
    static Path childJar;
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "pathclassloader-prelink-app");
        Path appJar = Path.of("app", "app.jar").toAbsolutePath();
        Path appClasses = compile(src.resolve("src"), "app-classes", pclJar + File.pathSeparator + System.getProperty("test.class.path"), null);
        JarUtils.createJarFile(appJar, appClasses);
        childJar = Path.of("child.jar").toAbsolutePath();
        JarUtils.createJarFile(childJar, compile(src.resolve("child"), "child-classes", appClasses.toString(), null));
        Path changedJar = Path.of("changed.jar").toAbsolutePath();
        JarUtils.createJarFile(changedJar, compile(src.resolve("src"), "changed-classes",
            pclJar + File.pathSeparator + System.getProperty("test.class.path"), "count++;"));
        classPath = pclJar + File.pathSeparator + appJar;

        System.out.println("CASE: reference run without AOT");
        OutputAnalyzer reference = run(null, "off", List.of());
        reference.shouldHaveExitValue(0).shouldContain("LINK_APP_COMPLETED");
        String result = line(reference, "RESULT ");
        String loaderUser = line(reference, "LOADER_USER ");
        reference.shouldMatch("CHILD_RESULT LINKAGE_ERROR loader constraint violation: when resolving method "
                              + "'void poc.link.Registry.add\\(poc.link.Shape\\)'");

        System.out.println("CASE: prelinked cache");
        String prelinked = createCache("prelinked", List.of());
        OutputAnalyzer assembly = lastAssembly;
        if (Platform.isDebugBuild()) {
            assembly.shouldMatch("Verified [1-9][0-9]* archived SYSTEM member CP entries");
        }
        for (String name : PUBLISHED) {
            assembly.shouldContain("] custom poc.link." + name + " prelinked");
        }
        assembly.shouldContain("cannot AOT-link poc.link.PluginLikeLoader: super class is not AOT-linked")
                .shouldContain("custom poc.link.LoaderUser not prelinked: "
                               + "a verification constraint names a class outside the published set")
                .shouldMatch("custom system loader: 9 of 10 class\\(es\\) prelinked, [1-9][0-9]* builtin class\\(es\\) initiated")
                // field, virtual, interface and special method entries, within the set and to builtin classes
                .shouldMatch("archived field  CP entry \\[ *\\d+\\]: poc/link/Registry => poc/link/Registry.count:I")
                .shouldMatch("archived field  CP entry \\[ *\\d+\\]: poc/link/Registry => java/io/StreamTokenizer.ttype:I")
                .shouldMatch("reverted field  CP entry \\[ *\\d+\\]: poc/link/Registry => java/io/StreamTokenizer.sval:Ljava/lang/String;")
                // an inherited field, resolved through the subclass: Rect.width is declared by AbstractShape
                .shouldMatch("archived field  CP entry \\[ *\\d+\\]: poc/link/Rect => poc/link/Rect.width:I")
                // entries to a class of the set that is not a supertype are not archived (resolved on use)
                .shouldNotMatch("archived method CP entry \\[ *\\d+\\]: poc/link/LinkApp poc/link/Registry.add:\\(Lpoc/link/Shape;\\)V")
                .shouldNotMatch("archived interface method CP entry \\[ *\\d+\\]: poc/link/Registry poc/link/Shape.area:\\(\\)I")
                // Reference signatures must go through ordinary resolution to establish loader constraints.
                .shouldMatch("reverted method CP entry \\[ *\\d+\\]: poc/link/Registry java/util/List.add:\\(Ljava/lang/Object;\\)Z")
                .shouldMatch("archived interface method CP entry \\[ *\\d+\\]: poc/link/Registry java/util/List.size:\\(\\)I")
                .shouldMatch("archived method CP entry \\[ *\\d+\\]: poc/link/Rect poc/link/AbstractShape.<init>:\\(I\\)V")
                .shouldMatch("reverted method CP entry \\[ *\\d+\\]: poc/link/Registry java/lang/StringBuilder.append:\\(C\\)Ljava/lang/StringBuilder;")
                .shouldMatch("archived method CP entry \\[ *\\d+\\]: poc/link/Registry java/lang/Number.longValue:\\(\\)J")
                .shouldMatch("archived klass  CP entry \\[ *\\d+\\]: poc/link/Registry unreg => java/util/ArrayList boot")
                // A class of the loader that is not AOT-linked keeps only the upstream entries of unregistered classes
                // (holder and supertypes), not those the training kept for the set.
                .shouldMatch("archived klass  CP entry \\[ *\\d+\\]: poc/link/PluginLikeLoader unreg => com/intellij/util/lang/UrlClassLoader app\\R")
                .shouldNotMatch("archived klass  CP entry \\[ *\\d+\\]: poc/link/PluginLikeLoader unreg => .*\\(not supertype\\)")
                .shouldMatch("reverted klass  CP entry \\[ *\\d+\\]: poc/link/PluginLikeLoader unreg => java/util/ArrayList\\R");
        lastTraining.shouldMatch("CDS record loader constraint for class: poc.link.Square constraint_name: java/lang/String "
                                 + "loader\\[0\\]: com.intellij.util.lang.PathClassLoader");

        System.out.println("CASE: replay of the prelinked cache");
        OutputAnalyzer out = run(prelinked, "on", List.of());
        checkSameBehavior(out, result, loaderUser);
        // The CP cache entries are resolved before the first use of the classes.
        for (String name : new String[] {"Registry", "Rect", "Square", "AbstractShape"}) {
            out.shouldMatch("RESOLVED_BEFORE_USE " + name + " fields=[1-9][0-9]* methods=[1-9][0-9]*");
        }
        // prelink keeps the bytecode verification of the assembly and the vtable/itable of the cache; the
        // verification constraints are checked at every link (the classes they name may change later)
        for (String name : PUBLISHED) {
            out.shouldMatch("custom poc\\.link\\." + name + " linked: verification constraints checked now \\([0-9]+\\), "
                            + "bytecodes verified during assembly, vtable/itable from the AOT cache");
        }
        out.shouldContain("[CDS add loader constraint for class poc.link.Square symbol java/lang/String")
           .shouldContain("[CDS add loader constraint for class poc.link.Counter symbol java/lang/String")
           // not prelinked: checked and initialized at first use, as on the ordinary path
           .shouldMatch("custom poc.link.LoaderUser linked: verification constraints checked now \\([0-9]+\\), bytecodes verified (during assembly|now), "
                        + "vtable/itable initialized now")
           .shouldContain("check_verification_constraint: poc.link.LoaderUser: poc.link.PluginLikeLoader must be subclass of java.lang.ClassLoader")
           .shouldNotContain("custom poc.link.PluginLikeLoader");

        System.out.println("CASE: control cache (-XX:-AOTPrelinkCustomSystemLoaderClasses)");
        String control = createCache("control", List.of("-XX:-AOTPrelinkCustomSystemLoaderClasses"));
        lastAssembly.shouldContain("custom system loader: 0 of 10 class(es) prelinked, 0 builtin class(es) initiated")
                    .shouldNotMatch("archived (field |interface method|method) *CP entry .*: poc/link/");
        OutputAnalyzer controlRun = run(control, "on", List.of());
        checkSameBehavior(controlRun, result, loaderUser);
        for (String name : new String[] {"Registry", "Rect", "Square", "AbstractShape"}) {
            controlRun.shouldContain("RESOLVED_BEFORE_USE " + name + " fields=0 methods=0");
        }
        controlRun.shouldMatch("custom poc.link.Registry linked: verification constraints checked now \\([0-9]+\\), bytecodes verified (during assembly|now), "
                               + "vtable/itable initialized now");

        System.out.println("CASE: changed class bytes in the same JAR");
        Files.copy(changedJar, Path.of("app", "app.jar"), StandardCopyOption.REPLACE_EXISTING);
        run(prelinked, "on", List.of()).shouldHaveExitValue(1)
            .shouldContain("This file is not the one used while building the AOT cache")
            .shouldNotContain("LINK_APP_COMPLETED");
        OutputAnalyzer changed = run(prelinked, "auto", List.of());
        changed.shouldHaveExitValue(0)
               .shouldContain("This file is not the one used while building the AOT cache")
               .shouldContain("count=6")
               // no cache: nothing is resolved in advance (-1: the class has no CP cache before it is linked)
               .shouldMatch("RESOLVED_BEFORE_USE Registry fields=(0|-1) methods=(0|-1)")
               .shouldContain("LINK_APP_COMPLETED");
    }

    static void checkSameBehavior(OutputAnalyzer out, String result, String loaderUser) {
        out.shouldHaveExitValue(0)
           .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
           .shouldContain(result)
           .shouldContain(loaderUser)
           .shouldContain("DEFINING_LOADER_OK com.intellij.util.lang.PathClassLoader")
           .shouldMatch("CHILD_RESULT LINKAGE_ERROR loader constraint violation: when resolving method "
                        + "'void poc.link.Registry.add\\(poc.link.Shape\\)'")
           .shouldContain("LINK_APP_COMPLETED")
           .shouldNotContain("A fatal error has been detected");
    }

    static String line(OutputAnalyzer out, String prefix) {
        return out.getStdout().lines().filter(l -> l.startsWith(prefix)).findFirst()
                  .orElseThrow(() -> new RuntimeException("missing " + prefix));
    }

    static Path compile(Path sources, String name, String cp, String changeCount) throws Exception {
        Path copy = Path.of(name + "-src");
        try (var files = Files.walk(sources)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                Path target = copy.resolve(sources.relativize(f));
                Files.createDirectories(target.getParent());
                String text = Files.readString(f);
                if (changeCount != null && f.getFileName().toString().equals("Registry.java")) {
                    text = text.replace(changeCount, "count += 2;");
                }
                Files.writeString(target, text);
            }
        }
        Path classes = Path.of(name);
        if (!CompilerUtils.compile(copy, classes, "-cp", cp)) {
            throw new RuntimeException("Compilation failed: " + name);
        }
        return classes;
    }

    static List<String> options(List<String> extra) {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-XX:+AOTAllowCustomSystemClassLoader", "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=com.intellij.util.lang.PathClassLoader",
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return options;
    }

    static OutputAnalyzer lastTraining;
    static OutputAnalyzer lastAssembly;

    static String createCache(String name, List<String> extra) throws Exception {
        String config = name + ".aotconfig";
        String cache = Path.of(name + ".aot").toAbsolutePath().toString();
        List<String> training = options(extra);
        training.addAll(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=" + config,
                                "-Xlog:aot=info,class+loader+constraints=info", "poc.link.LinkApp", childJar.toString()));
        lastTraining = java(training).shouldHaveExitValue(0).shouldContain("LINK_APP_COMPLETED");
        List<String> assembly = options(extra);
        assembly.addAll(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=" + config, "-XX:AOTCache=" + cache,
                                "-Xlog:aot+link=info,aot+resolve=trace"));
        lastAssembly = java(assembly).shouldHaveExitValue(0).shouldNotContain("A fatal error has been detected");
        return cache;
    }

    static OutputAnalyzer run(String cache, String mode, List<String> extra) throws Exception {
        List<String> options = options(extra);
        options.add("-XX:AOTMode=" + mode);
        if (cache != null) {
            options.add("-XX:AOTCache=" + cache);
        }
        options.addAll(List.of("-Xlog:aot=info,aot+link=debug,aot+verification=trace,class+loader+constraints=info,class+load=info",
                               "poc.link.LinkApp", childJar.toString()));
        return java(options).shouldNotContain("A fatal error has been detected");
    }

    static OutputAnalyzer java(List<String> options) throws Exception {
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }
}
