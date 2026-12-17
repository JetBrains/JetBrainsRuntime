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
 * @summary Acquire the class-loading lock before claiming an archive entry, including under JVMTI reentry.
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=600 PathClassLoaderAOTMonitorOrder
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
public class PathClassLoaderAOTMonitorOrder {
    static String classPath;
    static final String DUPLICATE_BASE = "java.lang.LinkageError: loader com.intellij.util.lang.PathClassLoader @[0-9a-f]+ "
                                         + "attempted duplicate class definition for poc.lazy.Base\\.";

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        String agent = Path.of(System.getProperty("test.nativepath"), System.mapLibraryName("LateClassFileLoadHook"))
                           .toAbsolutePath().toString();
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
        // a class outside the JAR (and so outside the set), defined from bytes as a generated proxy
        Path genSrc = Path.of("gen-src", "poc", "lazy");
        Files.createDirectories(genSrc);
        Files.writeString(genSrc.resolve("Generated.java"), "package poc.lazy; public class Generated {}\n");
        if (!CompilerUtils.compile(Path.of("gen-src"), Path.of("gen-classes"))) {
            throw new RuntimeException("Compilation of poc.lazy.Generated failed");
        }
        String generated = Path.of("gen-classes", "poc", "lazy", "Generated.class").toAbsolutePath().toString();
        String cache = Path.of("monitor-order.aot").toAbsolutePath().toString();
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=monitor.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=monitor.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);
        List<String> lazy = List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache);
        List<String> off = List.of("-XX:AOTMode=off");

        for (List<String> mode : List.of(off, lazy)) {
            boolean aot = mode == lazy;
            System.out.println("CASE (" + mode.get(0) + "): B installs Base as the supertype of Sub, its hook requests Base "
                               + "through loadClass, A requests Base through loadClass");
            app(mode, "monitororder", agent, "sub")
                .shouldContain("HOOK_GATE opened")
                .shouldContain("MONITORORDER A class class poc.lazy.Base")
                .shouldMatch("MONITORORDER B " + DUPLICATE_BASE)                   // the ordinary reentry outcome
                .shouldContain("MONITORORDER Base shared=false");
            System.out.println("CASE (" + mode.get(0) + "): B asks hasLoadedClass(Base), A's hook requests Base");
            app(mode, "monitororder", agent, "has")
                .shouldContain("MONITORORDER B class false")                       // nothing installed, no claim
                .shouldContain("HOOK_GATE opened")
                .shouldMatch("MONITORORDER A " + DUPLICATE_BASE);
            System.out.println("CASE (" + mode.get(0) + "): findLoadedClass without the lock does not install");
            app(mode, "unlockedlookup", agent, "none")
                .shouldContain("UNLOCKED before has=false find=null " + (aot ? "alive=0 state=0x0" : "alive=0 state=0xffffffff"))
                .shouldContain("UNLOCKED after has=true find=true " + (aot ? "alive=1 state=0x201" : "alive=1 state=0xffffffff"));
            System.out.println("CASE (" + mode.get(0) + "): IntelliJ paths: loadClassWithPrecomputedMeta, unlocked define of a generated name");
            app(mode, "intellijpaths", agent, generated)
                .shouldContain("PATHS precomputed class class poc.lazy.Leaf shared=" + aot + " "
                               + (aot ? "alive=1 state=0x201" : "alive=1 state=0xffffffff"))
                .shouldContain("PATHS generated loadClass java.lang.ClassNotFoundException: poc.lazy.Generated")
                .shouldContain("PATHS generated consumeClassData class class poc.lazy.Generated alive=1 state=0xffffffff");
            System.out.println("CASE (" + mode.get(0) + "): definitions from bytes without and under the class-loading lock");
            OutputAnalyzer direct = app(mode, "directdefine", agent, "none");
            if (aot) {
                // without the lock: defined from the bytes, the archived Base withdrawn; Sub (its subtype), defined
                // under its lock from its own class file, is withdrawn too and defined from the bytes
                direct.shouldContain("DIRECT unlocked class class poc.lazy.Base alive=1 state=0x400")
                      .shouldContain("Withdrawn AOT-linked class poc.lazy.Base of the custom system class loader: "
                                     + "defined from bytes without the class-loading lock of its name")
                      .shouldContain("Withdrawn AOT-linked class poc.lazy.Sub of the custom system class loader: defined from bytes under the class-loading lock of its name")
                      .shouldMatch("DIRECT locked class class poc.lazy.Sub alive=1 state=0x4")
                      .shouldContain("DIRECT after base shared=false sub shared=false superOk=true unlockedSame=true lockedSame=true");
            } else {
                direct.shouldContain("DIRECT unlocked class class poc.lazy.Base")
                      .shouldContain("DIRECT locked class class poc.lazy.Sub")
                      .shouldContain("DIRECT after base shared=false sub shared=false superOk=true unlockedSame=true lockedSame=true");
            }
        }
    }

    static OutputAnalyzer app(List<String> mode, String appMode, String agent, String arg) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", appMode, "none", agent, arg));
        return java(options).shouldHaveExitValue(0).shouldNotContain("DEADLOCK_SUSPECTED")
                            .shouldContain("LAZY_APP_COMPLETED " + appMode);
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
