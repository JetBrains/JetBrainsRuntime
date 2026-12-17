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
 * @summary Decline SYSTEM binding when a JVMCI compiler is enabled.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.jvmci
 * @requires vm.flagless
 * @library /test/lib
 * @run main/othervm/timeout=600 PathClassLoaderAOTJVMCI
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTJVMCI {
    static final String LOADER = "com.intellij.util.lang.PathClassLoader";
    static final String[] JVMCI_PACKAGES = {"services", "runtime", "code", "meta"};
    static final String DECLINE = "AOT-linked classes for the custom system class loader: a JVMCI compiler is used";

    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"));

        Path appJar = Path.of("app.jar").toAbsolutePath();
        if (!CompilerUtils.compile(src.resolve("pathclassloader-app"), Path.of("app-classes"), "-cp", pclJar.toString())) {
            throw new RuntimeException("Compilation of the application failed");
        }
        JarUtils.createJarFile(appJar, Path.of("app-classes"));

        // A JVMCI compiler that installs nothing, found through JVMCIServiceLocator on the class path.
        List<String> javac = new ArrayList<>(List.of("--add-modules=jdk.internal.vm.ci"));
        javac.addAll(jvmciExports());
        Path compilerClasses = Path.of("jvmci-classes");
        if (!CompilerUtils.compile(src.resolve("jvmci-compiler"), compilerClasses, javac.toArray(String[]::new))) {
            throw new RuntimeException("Compilation of the test JVMCI compiler failed");
        }
        Path services = compilerClasses.resolve("META-INF/services/jdk.vm.ci.services.JVMCIServiceLocator");
        Files.createDirectories(services.getParent());
        Files.copy(src.resolve("jvmci-compiler/META-INF/services/jdk.vm.ci.services.JVMCIServiceLocator"), services);
        Path compilerJar = Path.of("jvmci.jar").toAbsolutePath();
        JarUtils.createJarFile(compilerJar, compilerClasses);

        classPath = pclJar + File.pathSeparator + appJar + File.pathSeparator + compilerJar;

        // The cache is created in advance without a JVMCI compiler. The options that a JVMCI compiler
        // changes and that the cache checks (the module options of EnableJVMCI and the type profile
        // settings that UseJVMCICompiler sets ergonomically) are the same in all phases, so the cache
        // itself is accepted and only the custom set can be declined.
        String cache = Path.of("jvmci.aot").toAbsolutePath().toString();
        java(options(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=jvmci.aotconfig", "poc.app.App")))
            .shouldHaveExitValue(0).shouldContain("APP_COMPLETED");
        java(options(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=jvmci.aotconfig", "-XX:AOTCache=" + cache,
                             "-Xlog:aot+link=info")))
            .shouldHaveExitValue(0)
            .shouldContain("wrote 3 class(es) for category custom");

        System.out.println("CASE: lazy, JVMCI interface without a JVMCI compiler: bound, installed on request");
        run(cache, "on", false).shouldHaveExitValue(0)
            .shouldContain("Bound 3 AOT-linked class(es) in the custom system class loader")
            .shouldContain("RESULT=42")
            .shouldContain("APP_COMPLETED")
            .shouldNotContain(DECLINE);
        System.out.println("CASE: lazy, JVMCI compiler, AOTMode=auto: declined at the binding, the application runs");
        run(cache, "auto", true).shouldHaveExitValue(0)
            .shouldContain("Not publishing " + DECLINE)
            .shouldNotContain("Bound ").shouldNotContain("Binding ")
            .shouldNotContain("[aot,load     ] custom ")
            .shouldContain("TEST_JVMCI_COMPILER_CREATED")
            .shouldContain("RESULT=42")
            .shouldContain("DEFINING_LOADER_OK")
            .shouldContain("APP_COMPLETED");
        System.out.println("CASE: lazy, JVMCI compiler, AOTMode=on: exits at the binding");
        run(cache, "on", true).shouldHaveExitValue(1)
            .shouldContain("Unable to publish " + DECLINE)
            .shouldContain("Unable to use AOT cache.")
            .shouldNotContain("Bound ")
            .shouldNotContain("[aot,load     ] custom ")
            .shouldNotContain("SYSTEM_LOADER=");
    }

    static List<String> jvmciExports() {
        List<String> exports = new ArrayList<>();
        for (String p : JVMCI_PACKAGES) {
            exports.add("--add-exports=jdk.internal.vm.ci/jdk.vm.ci." + p + "=ALL-UNNAMED");
        }
        return exports;
    }

    static List<String> options(List<String> extra) {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
            "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=" + LOADER,
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
            "-XX:+EnableJVMCI", "-XX:TypeProfileLevel=0", "-XX:TypeProfileWidth=8",
            "-cp", classPath));
        options.addAll(jvmciExports());
        options.addAll(extra);
        return options;
    }

    static OutputAnalyzer run(String cache, String mode, boolean jvmciCompiler, String... flags) throws Exception {
        List<String> extra = new ArrayList<>(List.of(flags));
        if (jvmciCompiler) {
            // EagerJVMCI creates the compiler right after initPhase3, so its creation is observable
            // even if no method becomes hot.
            extra.addAll(List.of("-XX:+UseJVMCICompiler", "-XX:+EagerJVMCI"));
        }
        extra.addAll(List.of("-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache,
                             "-Xlog:aot=info,aot+load=info", "poc.app.App"));
        return java(options(extra)).shouldNotContain("A fatal error has been detected");
    }

    static OutputAnalyzer java(List<String> options) throws Exception {
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }
}
