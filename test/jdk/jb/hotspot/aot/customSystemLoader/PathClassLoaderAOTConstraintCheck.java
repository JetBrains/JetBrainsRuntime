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
 * @summary Check archived verification constraints when a SYSTEM class is linked.
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=900 PathClassLoaderAOTConstraintCheck
 */

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTConstraintCheck {
    static String classPath;
    static String cache;
    static final List<String> LAZY = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path app = Path.of(System.getProperty("test.src"), "lazy-app");
        // the application with the classes of these tests (src + vsrc); WImpl only for compiling, not in the JAR
        Path sources = Path.of("vtest-sources");
        for (String root : List.of("src", "vsrc", "wimpl-ok")) {
            copyTree(app.resolve(root), sources);
        }
        Path classes = Path.of("vtest-classes");
        String cp = pclJar + File.pathSeparator + System.getProperty("test.class.path");
        if (!CompilerUtils.compile(sources, classes, "-cp", cp)) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path okImpl = Path.of("wimpl-ok", "poc", "lazy", "WImpl.class").toAbsolutePath();
        Files.createDirectories(okImpl.getParent());
        Files.move(classes.resolve("poc/lazy/WImpl.class"), okImpl);
        Path badImpl = compileOne(app.resolve("wimpl-bad"), "wimpl-bad", classes, "WImpl");
        Path badVImpl = compileOne(app.resolve("vimpl-bad"), "vimpl-bad", classes, "VImpl");
        Path bodyVImpl = compileOne(app.resolve("vimpl-body"), "vimpl-body", classes, "VImpl");
        Path appJar = Path.of("vtest-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, classes);
        classPath = pclJar + File.pathSeparator + appJar;
        cache = Path.of("vtest.aot").toAbsolutePath().toString();
        LAZY.addAll(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache));

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=vtest.aotconfig", "-Dlazy.vtest=" + okImpl,
                     "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("WIMPL poc.lazy.WImpl").shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=vtest.aotconfig", "-XX:AOTCache=" + cache, "-Xlog:aot+link=debug"))
            .shouldHaveExitValue(0)
            .shouldContain("custom poc.lazy.VUser prelinked")
            .shouldMatch("custom poc.lazy.WUser not prelinked: a verification constraint names a class outside the published set");

        System.out.println("CASE: linking the prelinked VUser loads VImpl (named by its constraint, not a supertype)");
        app(LAZY, "vlink")
            .shouldContain("VLINK_BEFORE alive=0 state=0x0")                        // archived, not installed
            .shouldContain("VLINK class class poc.lazy.VUser")
            .shouldContain("check_verification_constraint: poc.lazy.VUser: poc.lazy.VImpl must be subclass of poc.lazy.VBase")
            .shouldMatch("custom poc.lazy.VUser linked: verification constraints checked now \\([1-9][0-9]*\\), "
                         + "bytecodes verified during assembly, vtable/itable from the AOT cache")
            .shouldContain("VLINK_AFTER alive=1 state=0x201");                     // installed by the link (READY)
        app(List.of("-XX:AOTMode=off"), "vlink")
            .shouldContain("VLINK_BEFORE alive=0")
            .shouldContain("VLINK class class poc.lazy.VUser")
            .shouldContain("VLINK_AFTER alive=1");

        System.out.println("CASE: compatible WImpl: WUser links (lazy and off)");
        for (List<String> mode : List.of(LAZY, List.of("-XX:AOTMode=off"))) {
            app(mode, "wlink", okImpl.toString())
                .shouldContain("DEFINE class class poc.lazy.WImpl")
                .shouldContain("WLINK1 class class poc.lazy.WUser")
                .shouldContain("WLINK2 class class poc.lazy.WUser")
                .shouldContain("WMAKE poc.lazy.WImpl");
        }
        System.out.println("CASE: incompatible WImpl: VerifyError, also on the repeated request; WUser stays unlinked");
        OutputAnalyzer lazyBad = app(LAZY, "wlink", badImpl.toString())
            .shouldContain("DEFINE class class poc.lazy.WImpl")
            .shouldMatch("WLINK1 java.lang.VerifyError: ")
            .shouldMatch("WLINK2 java.lang.VerifyError: ")
            .shouldContain("check_verification_constraint: poc.lazy.WUser: poc.lazy.WImpl must be subclass of poc.lazy.WBase")
            .shouldContain("WUSER alive=1 state=0x201")                            // installed, loaded, not linked
            .shouldNotContain("custom poc.lazy.WUser linked");
        OutputAnalyzer offBad = app(List.of("-XX:AOTMode=off"), "wlink", badImpl.toString())
            .shouldContain("DEFINE class class poc.lazy.WImpl")
            .shouldMatch("WLINK1 java.lang.VerifyError: ")
            .shouldMatch("WLINK2 java.lang.VerifyError: ");
        System.out.println("VERIFY_ERRORS lazy: " + lines(lazyBad, "WLINK1 ") + " off: " + lines(offBad, "WLINK1 "));

        System.out.println("CASE: an agent attached after the start replaces VImpl before VUser is linked");
        String agent = Path.of(System.getProperty("test.nativepath"), System.mapLibraryName("LateClassFileLoadHook"))
                           .toAbsolutePath().toString();
        for (List<String> mode : List.of(LAZY, List.of("-XX:AOTMode=off"))) {
            List<String> options = new ArrayList<>(mode);
            options.add("-XX:+EnableDynamicAgentLoading");
            System.out.println("  incompatible (not a VBase): VerifyError at VUser's link (" + mode.get(0) + ")");
            OutputAnalyzer bad = app(options, "vagent", "none", agent, badVImpl.toString())
                .shouldContain("AGENT_ATTACHED replace")
                .shouldMatch("VAGENT_LINK java.lang.VerifyError: ")
                .shouldContain("VAGENT_VIMPL class class poc.lazy.VImpl");
            expectCount(bad, "CFLH replaced poc/lazy/VImpl (" + Files.size(badVImpl) + " bytes)", 1);
            System.out.println("  only a method body changed: VUser links and runs the new body (" + mode.get(0) + ")");
            OutputAnalyzer body = app(options, "vagent", "none", agent, bodyVImpl.toString())
                .shouldContain("VAGENT_LINK class class poc.lazy.VUser")
                .shouldContain("VAGENT_TAG value vimpl-body");
            expectCount(body, "CFLH replaced poc/lazy/VImpl (" + Files.size(bodyVImpl) + " bytes)", 1);
            if (mode == LAZY) {
                bad.shouldContain("check_verification_constraint: poc.lazy.VUser: poc.lazy.VImpl must be subclass of poc.lazy.VBase")
                   .shouldContain("Withdrawn AOT-linked class poc.lazy.VImpl of the custom system class loader: ClassFileLoadHook is enabled");
                body.shouldContain("Withdrawn AOT-linked class poc.lazy.VImpl of the custom system class loader: ClassFileLoadHook is enabled");
            }
        }
    }

    static void expectCount(OutputAnalyzer out, String line, int expected) {
        long n = out.getStdout().lines().filter(l -> l.equals(line)).count();
        if (n != expected) {
            throw new RuntimeException("expected " + expected + " x '" + line + "', got " + n);
        }
    }

    static String lines(OutputAnalyzer out, String prefix) {
        return out.getStdout().lines().filter(l -> l.startsWith(prefix)).toList().toString();
    }

    static Path compileOne(Path src, String dir, Path classes, String name) throws Exception {
        if (!CompilerUtils.compile(src, Path.of(dir), "-cp", classes.toString())) {
            throw new RuntimeException("Compilation of " + src + " failed");
        }
        return Path.of(dir, "poc", "lazy", name + ".class").toAbsolutePath();
    }

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                Path target = to.resolve(from.relativize(f).toString());
                Files.createDirectories(target.getParent());
                Files.copy(f, target);
            }
        }
    }

    static OutputAnalyzer app(List<String> mode, String appMode, String... appArgs) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-Xlog:aot=info,aot+link=debug,aot+verification=trace", "poc.lazy.LazyApp", appMode));
        options.addAll(List.of(appArgs));
        return java(options).shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED " + appMode)
                            .shouldNotContain("A fatal error has been detected");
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
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }
}
