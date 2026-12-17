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
 * @summary Check AOT binding of the IntelliJ PathClassLoader and its class path.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @run main/othervm/native/timeout=900 PathClassLoaderAOTLinking
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires a JAR with the real com.intellij.util.lang.PathClassLoader and its dependencies, with the
// binding method of protocol v1 (jbrAotSystemLoaderBinding), passed with -vmoption:-Dpathclassloader.jar=<path>.
public class PathClassLoaderAOTLinking {
    static final String LOADER = "com.intellij.util.lang.PathClassLoader";

    static Path pclJar;
    static Path appJar;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "pathclassloader-app");
        appJar = buildApp(src, "app", false);
        Path changedJar = buildApp(src, "changed", true);

        System.out.println("CASE: training, assembly and production with a sibling PathClassLoader");
        String classPath = pclJar + java.io.File.pathSeparator + appJar;
        String cache = createCache("linked", true, classPath, "sibling", appJar.toString());
        // First training: no cache exists; the JDK binds the loader and the VM records its descriptor.
        lastTraining.shouldContain("Recorded the custom system class loader descriptor");
        OutputAnalyzer assembly = lastAssembly;
        assembly.shouldContain("] custom poc.app.Leaf")
                .shouldContain("] custom poc.app.Dependent")
                // resolved in training, but Leaf is not a supertype of Dependent: not archived (installed on its own)
                .shouldNotMatch("archived klass  CP entry \\[ *\\d+\\]: poc/app/Dependent unreg => poc/app/Leaf unreg")
                .shouldContain("wrote 3 class(es) for category custom");
        // The sibling's duplicate classes are excluded in favor of the supported loader's classes.
        lastTraining.shouldContain("Skipping poc/app/Leaf: Duplicated unregistered class");

        OutputAnalyzer out = run(cache, "on", true, List.of(), "sibling", appJar.toString());
        out.shouldHaveExitValue(0)
           .shouldContain("Bound 3 AOT-linked class(es) in the custom system class loader")
           .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false")   // installed on request
           .shouldContain("PACKAGE_DEFINED=true")
           .shouldContain("RESULT=42")
           .shouldContain("DEFINING_LOADER_OK")
           .shouldContain("SIBLING_OK result=42")
           .shouldContain("APP_COMPLETED");
        checkBefore(out, "SYSTEM_LOADER=" + LOADER, "[aot,load     ] custom poc.app.Leaf");
        // The sibling defines its own copy from the JAR; only the system loader gets the cached class.
        checkCount(out, "poc.app.Leaf source: shared objects file", 1);
        checkCount(out, "poc.app.Dependent source: shared objects file", 1);

        // The ordinary path defines classes with the loader's defaultDomain (ClassLoader.preDefineClass
        // replaces the null domain passed by UrlClassLoader). Installed classes must get the same object,
        // not the AllPermission domain that Class.getProtectionDomain() returns for a null domain.
        for (String mode : new String[] {"on", "off"}) {
            System.out.println("CASE: ProtectionDomain of installed and ordinary classes, AOTMode=" + mode);
            OutputAnalyzer pd = run(cache, mode, true, List.of(), "probe");
            pd.shouldHaveExitValue(0)
              .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false")
              .shouldNotContain("poc.app.LateProbe source: shared objects file")
              .shouldContain("APP_COMPLETED");
            for (String name : new String[] {"poc.app.Leaf", "poc.app.Dependent", "poc.app.LateProbe"}) {
                pd.shouldContain("PD " + name + " sameAsOrdinary=true loaderBound=true"
                    + " codeSource=location:null,certificates:null permissions=null allPermission=false");
            }
        }

        System.out.println("CASE: AOT disabled");
        run(cache, "off", true, List.of()).shouldHaveExitValue(0)
           .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false")
           .shouldContain("PACKAGE_DEFINED=true")
           .shouldContain("APP_COMPLETED");

        for (String mode : new String[] {"on", "auto"}) {
            System.out.println("CASE: production flag off, AOTMode=" + mode);
            checkRejected(run(cache, mode, false, List.of()), mode,
                "It cannot be used with -XX:-AOTLinkCustomSystemLoaderClasses");

            System.out.println("CASE: loader refuses the binding, AOTMode=" + mode);
            checkDeclined(run(cache, mode, true, List.of("-Didea.aot.class.loader.registration=false")), mode,
                "the binding method failed: java.lang.IllegalStateException: AOT binding disabled");

            System.out.println("CASE: JVMTI environment at registration, AOTMode=" + mode);
            // the classes are installed on request, so agents at startup are supported (PathClassLoaderAOTStartupAgents)
            run(cache, mode, true, List.of("-agentpath:" + agentPath())).shouldHaveExitValue(0)
                .shouldContain("JVMTI_ENV_CREATED")
                .shouldContain("Bound 3 AOT-linked class(es) in the custom system class loader")
                .shouldContain("RESULT=42")
                .shouldContain("APP_COMPLETED");

            System.out.println("CASE: changed delegation (different system loader class), AOTMode=" + mode);
            OutputAnalyzer delegation = run(cache, mode, true,
                List.of("-Djava.system.class.loader=com.intellij.util.lang.UrlClassLoader"));
            checkRejected(delegation, mode, "java.system.class.loader is not com.intellij.util.lang.PathClassLoader");
            if (mode.equals("auto")) {
                delegation.shouldContain("SYSTEM_LOADER=com.intellij.util.lang.UrlClassLoader");
            }

            System.out.println("CASE: changed class path order, AOTMode=" + mode);
            OutputAnalyzer shadowed = runWithClassPath(cache, mode,
                changedJar + java.io.File.pathSeparator + pclJar + java.io.File.pathSeparator + appJar);
            checkRejected(shadowed, mode, "does not match");
            if (mode.equals("auto")) {
                shadowed.shouldContain("RESULT=43");
            }
        }

        System.out.println("CASE: changed class bytes in the same JAR");
        Path mutableJar = Path.of("mutable", "app.jar").toAbsolutePath();
        Files.createDirectories(mutableJar.getParent());
        Files.copy(appJar, mutableJar);
        String mutableClassPath = pclJar + java.io.File.pathSeparator + mutableJar;
        String mutable = createCache("mutable", true, mutableClassPath);
        runWithClassPath(mutable, "on", mutableClassPath).shouldHaveExitValue(0)
            .shouldContain("Bound 3 AOT-linked class(es) in the custom system class loader");
        Files.copy(changedJar, mutableJar, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        for (String mode : new String[] {"on", "auto"}) {
            System.out.println("CASE: changed class bytes, AOTMode=" + mode);
            OutputAnalyzer changed = runWithClassPath(mutable, mode, mutableClassPath);
            checkRejected(changed, mode, "This file is not the one used while building the AOT cache");
            if (mode.equals("auto")) {
                changed.shouldContain("RESULT=43");
            }
        }

        System.out.println("CASE: AOTLinkCustomSystemLoaderClasses requires AOTAllowCustomSystemClassLoader");
        ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(
            "-XX:+UnlockExperimentalVMOptions", "-XX:-AOTAllowCustomSystemClassLoader",
            "-XX:+AOTLinkCustomSystemLoaderClasses", "-version"))
            .shouldHaveExitValue(1)
            .shouldContain("-XX:+AOTLinkCustomSystemLoaderClasses requires -XX:+AOTAllowCustomSystemClassLoader");

        for (String mode : new String[] {"on", "off"}) {
            System.out.println("CASE: classpath and transformer changes after registration, AOTMode=" + mode);
            OutputAnalyzer mutate = run(cache, mode, true, List.of(), "mutate", pclJar.toString());
            mutate.shouldHaveExitValue(0).shouldContain("APPEND_ALLOWED").shouldContain("APP_COMPLETED");
            if (mode.equals("on")) {
                mutate.shouldContain("RESET_REFUSED unchanged=true")
                      .shouldContain("SET_TRANSFORMER_REFUSED");
            } else {
                mutate.shouldContain("RESET_ALLOWED")
                      .shouldContain("SET_TRANSFORMER_ALLOWED");
            }
        }

        for (String mode : new String[] {"auto", "on"}) {
            System.out.println("CASE: repeated binding calls after publication, AOTMode=" + mode);
            run(cache, mode, true, List.of(), "reregister").shouldHaveExitValue(0)
               .shouldContain("Bound 3 AOT-linked class(es) in the custom system class loader")
               .shouldContain("REBIND_FOREIGN=refused IllegalArgumentException")
               .shouldContain("REBIND_JDK_GUARD_CONCURRENT_ACCEPTED=0 guard_unchanged=true")
               .shouldContain("RESET_REFUSED unchanged=true")
               .shouldContain("SET_TRANSFORMER_REFUSED")
               .shouldContain("APP_COMPLETED");
        }

        System.out.println("CASE: binding call from application code after the loader refused the JDK's call");
        run(cache, "auto", true, List.of("-Didea.aot.class.loader.registration=false"), "reregister")
           .shouldHaveExitValue(0)
           .shouldContain("Not publishing AOT-linked classes for the custom system class loader: the binding method failed")
           .shouldContain("REBIND_FOREIGN=refused IllegalArgumentException")
           .shouldContain("REBIND_JDK_GUARD none")
           .shouldContain("RESET_ALLOWED")
           .shouldNotContain("[aot,load     ] custom ")
           .shouldContain("APP_COMPLETED");

        for (String mode : new String[] {"on", "auto", "off"}) {
            System.out.println("CASE: direct ClassPath reset, writable getFiles() view, changing input collection, AOTMode=" + mode);
            OutputAnalyzer bypass = run(cache, mode, true, List.of(), "bypass");
            bypass.shouldHaveExitValue(0)
                  .shouldContain("FILES_VIEW_READONLY")
                  .shouldContain("FLIP_APPLIED=checked")
                  .shouldContain("APP_COMPLETED");
            if (mode.equals("off")) {
                bypass.shouldContain("DIRECT_RESET_ALLOWED");
            } else {
                bypass.shouldContain("Bound 3 AOT-linked class(es) in the custom system class loader")
                      .shouldContain("DIRECT_RESET_REFUSED unchanged=true");
            }
        }

        System.out.println("CASE: BytecodeTransformer set after registration during training");
        String transformed = createCache("transform", true, classPath, "transform");
        lastTraining.shouldContain("Custom system class loader descriptor invalidated: setTransformer() after registration");
        // the loader stays registered for the rest of the training (its classes keep their loader type); without a
        // valid record the assembly links none of them
        lastAssembly.shouldContain("no loader descriptor was recorded during training")
                    .shouldNotContain("for category custom")
                    .shouldNotMatch("\\] custom poc\\.");
        run(transformed, "on", true, List.of(), "transform").shouldHaveExitValue(0)
           .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false")
           .shouldContain("LEAF_TRANSFORMED=true")
           .shouldContain("DEFINING_LOADER_OK")
           .shouldContain("RESULT=42");

        manifestCases();
        plainLoaderCase();

        System.out.println("CASE: directory in the effective search order");
        Path emptyDir = Path.of("empty-dir").toAbsolutePath();
        Files.createDirectories(emptyDir);
        createCache("directory", true, classPath + java.io.File.pathSeparator + emptyDir);
        lastTraining.shouldContain("Custom system class loader descriptor not recorded: "
                                   + "a search entry is not a regular file (directories are not supported)");
        lastAssembly.shouldNotContain("for category custom");

        System.out.println("CASE: AOTLinkCustomSystemLoaderClasses off in all phases keeps metadata-only sharing");
        String legacy = createCache("legacy", false, classPath);
        lastAssembly.shouldNotContain("for category custom");
        run(legacy, "on", false, List.of()).shouldHaveExitValue(0)
           .shouldContain("Using AOT-linked classes: true")
           .shouldNotContain("AOT-linked class(es) in the custom system class loader")
           .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false")
           .shouldContain("poc.app.Leaf source: shared objects file")
           .shouldMatch("class,resolve *\\] poc.app.Dependent poc.app.Leaf")
           .shouldContain("DEFINING_LOADER_OK");
        run(legacy, "on", true, List.of()).shouldHaveExitValue(0)
           .shouldNotContain("AOT-linked class(es) in the custom system class loader")
           .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false");
    }

    // Same java.class.path (a launcher JAR whose manifest Class-Path lists the application JAR) in all
    // runs, so the header and class-path checks pass; only PathClassLoader's effective search order differs.
    static void manifestCases() throws Exception {
        Path dir = Path.of("manifest").toAbsolutePath();
        Files.createDirectories(dir);
        Path manifestApp = dir.resolve("app.jar");
        Files.copy(appJar, manifestApp);
        Path launcherClasses = Path.of("launcher-classes");
        try (var jar = new java.util.jar.JarFile(pclJar.toFile())) {
            for (var e : java.util.Collections.list(jar.entries())) {
                if (!e.isDirectory() && !e.getName().startsWith("META-INF/")) {
                    Path out = launcherClasses.resolve(e.getName());
                    Files.createDirectories(out.getParent());
                    try (var in = jar.getInputStream(e)) {
                        Files.copy(in, out);
                    }
                }
            }
        }
        try (var jar = new java.util.jar.JarFile(appJar.toFile())) {
            for (var e : java.util.Collections.list(jar.entries())) {
                if (!e.isDirectory() && e.getName().endsWith(".class")) {
                    Path out = launcherClasses.resolve(e.getName());
                    Files.createDirectories(out.getParent());
                    try (var in = jar.getInputStream(e)) {
                        Files.copy(in, out);
                    }
                }
            }
        }
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.CLASS_PATH, "app.jar");
        Path launcher = dir.resolve("launcher.jar");
        JarUtils.createJarFile(launcher, manifest, launcherClasses, Path.of("."));

        System.out.println("CASE: training with idea.reset.classpath.from.manifest");
        String reset = "-Didea.reset.classpath.from.manifest=true";
        String cache = createCache("manifest", true, launcher.toString(), List.of(reset));
        lastTraining.shouldContain("Recorded the custom system class loader descriptor (1 search entries)");
        lastAssembly.shouldContain("wrote 3 class(es) for category custom");

        System.out.println("CASE: same property at replay");
        runWithClassPath(cache, "on", launcher.toString(), List.of(reset)).shouldHaveExitValue(0)
            .shouldContain("Bound 3 AOT-linked class(es) in the custom system class loader")
            .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false");

        for (String mode : new String[] {"on", "auto"}) {
            System.out.println("CASE: replay without the property (different search order), AOTMode=" + mode);
            OutputAnalyzer out = runWithClassPath(cache, mode, launcher.toString(), List.of());
            checkDeclined(out, mode, "loader descriptor mismatch: recorded 'entry=");
            out.shouldContain(launcher.toString() + "'");
        }
    }

    // A java.system.class.loader without the binding method: the JDK does not bind it, so training records
    // no descriptor, the cache has no SYSTEM set, and replay runs without publication or warnings.
    static void plainLoaderCase() throws Exception {
        System.out.println("CASE: system loader without the binding method");
        Path classes = Path.of("plain-classes");
        if (!CompilerUtils.compile(Path.of(System.getProperty("test.src"), "plain-loader"), classes)) {
            throw new RuntimeException("Compilation of the plain loader failed");
        }
        Path plainJar = Path.of("plain-loader.jar").toAbsolutePath();
        JarUtils.createJarFile(plainJar, classes);
        String cp = plainJar + java.io.File.pathSeparator + appJar;
        List<String> base = List.of("-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
                                    "-XX:+AOTLinkCustomSystemLoaderClasses",
                                    "-Djava.system.class.loader=poc.plain.PlainSystemLoader", "-cp", cp);
        String cache = Path.of("plain.aot").toAbsolutePath().toString();
        List<String> training = new ArrayList<>(base);
        training.addAll(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=plain.aotconfig", "-Xlog:aot=info",
                                "poc.plain.PlainSystemLoader"));
        java(training).shouldHaveExitValue(0)
            .shouldContain("RESULT=42")
            .shouldNotContain("Recorded the custom system class loader descriptor")
            .shouldNotContain("custom system class loader descriptor not recorded");
        List<String> assembly = new ArrayList<>(base);
        assembly.addAll(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=plain.aotconfig", "-XX:AOTCache=" + cache,
                                "-Xlog:aot+link=info"));
        java(assembly).shouldHaveExitValue(0).shouldNotContain("for category custom");
        for (String mode : new String[] {"on", "auto"}) {
            List<String> replay = new ArrayList<>(base);
            replay.addAll(List.of("-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache, "-Xlog:aot=info",
                                  "poc.plain.PlainSystemLoader"));
            java(replay).shouldHaveExitValue(0)
                .shouldContain("Using AOT-linked classes: true")
                .shouldContain("RESULT=42 loader=poc.plain.PlainSystemLoader")
                .shouldNotContain("AOT-linked class(es) in the custom system class loader")
                .shouldNotContain("custom system class loader to register")
                .shouldNotContain("Not publishing AOT-linked classes")
                .shouldContain("APP_COMPLETED");
        }
    }

    static String agentPath() {
        return Path.of(System.getProperty("test.nativepath"), System.mapLibraryName("PathClassLoaderAOTAgent")).toString();
    }

    static OutputAnalyzer lastTraining;
    static OutputAnalyzer lastAssembly;

    static Path buildApp(Path src, String name, boolean changeLeaf) throws Exception {
        Path sources = Path.of(name + "-src");
        Path classes = Path.of(name + "-classes");
        for (String f : new String[] {"App", "Dependent", "Leaf", "LateProbe"}) {
            Path file = sources.resolve("poc/app/" + f + ".java");
            Files.createDirectories(file.getParent());
            String text = Files.readString(src.resolve("poc/app/" + f + ".java"));
            if (changeLeaf && f.equals("Leaf")) {
                text = text.replace("return value;", "return value + 1;");
            }
            Files.writeString(file, text);
        }
        if (!CompilerUtils.compile(sources, classes, "-cp", pclJar.toString())) {
            throw new RuntimeException("Compilation failed: " + name);
        }
        Path jar = Path.of(name + ".jar").toAbsolutePath();
        JarUtils.createJarFile(jar, classes);
        return jar;
    }

    static List<String> options(boolean linkFlag, String classPath) {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
            "-XX:" + (linkFlag ? "+" : "-") + "AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=" + LOADER,
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
            "-cp", classPath));
        return options;
    }

    static OutputAnalyzer java(List<String> options) throws Exception {
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }

    static String createCache(String name, boolean linkFlag, String classPath, String... appArgs) throws Exception {
        return createCache(name, linkFlag, classPath, List.of(), appArgs);
    }

    static String createCache(String name, boolean linkFlag, String classPath, List<String> extra, String... appArgs)
            throws Exception {
        String config = name + ".aotconfig";
        String cache = Path.of(name + ".aot").toAbsolutePath().toString();
        List<String> training = options(linkFlag, classPath);
        training.addAll(extra);
        training.addAll(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=" + config, "-Xlog:aot=info",
                                "poc.app.App"));
        training.addAll(List.of(appArgs));
        lastTraining = java(training).shouldHaveExitValue(0).shouldContain("APP_COMPLETED");

        List<String> assembly = options(linkFlag, classPath);
        assembly.addAll(extra);
        assembly.addAll(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=" + config,
                                "-XX:AOTCache=" + cache, "-Xlog:aot+link=info,aot+resolve=trace"));
        lastAssembly = java(assembly).shouldHaveExitValue(0)
                                     .shouldNotContain("A fatal error has been detected");
        return cache;
    }

    static OutputAnalyzer run(String cache, String mode, boolean linkFlag, List<String> extra, String... appArgs)
            throws Exception {
        List<String> options = options(linkFlag, pclJar + java.io.File.pathSeparator + appJar);
        options.addAll(extra);
        options.addAll(List.of("-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache,
                               "-Xlog:aot=info,aot+load=info,class+load=info,class+resolve=debug",
                               "poc.app.App"));
        options.addAll(List.of(appArgs));
        return java(options).shouldNotContain("A fatal error has been detected");
    }

    static OutputAnalyzer runWithClassPath(String cache, String mode, String classPath) throws Exception {
        return runWithClassPath(cache, mode, classPath, List.of());
    }

    static OutputAnalyzer runWithClassPath(String cache, String mode, String classPath, List<String> extra)
            throws Exception {
        List<String> options = options(true, classPath);
        options.addAll(extra);
        options.addAll(List.of("-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache,
                               "-Xlog:aot=info,aot+load=info", "poc.app.App"));
        return java(options).shouldNotContain("A fatal error has been detected");
    }

    // A rejected cache is never partially used: AOTMode=on fails before main, AOTMode=auto
    // runs without the cache and without AOT-linked classes for any loader.
    static void checkRejected(OutputAnalyzer out, String mode, String diagnostic) {
        out.shouldContain(diagnostic)
           .shouldNotContain("AOT-linked class(es) in the custom system class loader")
           .shouldNotContain("[aot,load     ] custom ");
        if (mode.equals("on")) {
            out.shouldHaveExitValue(1).shouldNotContain("SYSTEM_LOADER=");
        } else {
            out.shouldHaveExitValue(0)
               .shouldNotContain("Using AOT-linked classes: true")
               .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false")
               .shouldContain("APP_COMPLETED");
        }
    }

    // The cache is mapped and used for builtin classes, but the custom set is never published:
    // AOTMode=on exits before main, AOTMode=auto loads all custom classes through the ordinary path.
    static void checkDeclined(OutputAnalyzer out, String mode, String diagnostic) {
        out.shouldContain(diagnostic)
           .shouldNotContain("AOT-linked class(es) in the custom system class loader")
           .shouldNotContain("[aot,load     ] custom ");
        if (mode.equals("on")) {
            out.shouldHaveExitValue(1).shouldNotContain("SYSTEM_LOADER=");
        } else {
            out.shouldHaveExitValue(0)
               .shouldContain("Using AOT-linked classes: true")
               .shouldContain("PRELOADED_BEFORE_USE Leaf=false Dependent=false")
               .shouldContain("DEFINING_LOADER_OK")
               .shouldContain("APP_COMPLETED");
        }
    }

    static void checkBefore(OutputAnalyzer out, String first, String second) {
        String s = out.getStdout();
        int a = s.indexOf(first);
        int b = s.indexOf(second);
        if (a < 0 || b < 0 || a > b) {
            throw new RuntimeException("Expected '" + first + "' before '" + second + "'");
        }
    }

    static void checkCount(OutputAnalyzer out, String text, int expected) {
        Matcher m = Pattern.compile(Pattern.quote(text)).matcher(out.getStdout());
        int n = 0;
        while (m.find()) {
            n++;
        }
        if (n != expected) {
            throw new RuntimeException("Expected " + expected + " occurrence(s) of '" + text + "', found " + n);
        }
    }
}
