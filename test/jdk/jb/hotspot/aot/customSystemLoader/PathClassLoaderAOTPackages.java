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
 * @summary Define packages for the SYSTEM set before installing any of its classes.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @run main/othervm/timeout=600 PathClassLoaderAOTPackages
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
public class PathClassLoaderAOTPackages {
    static final String LOADER = "com.intellij.util.lang.PathClassLoader";
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "package-app");
        if (!CompilerUtils.compile(src, Path.of("package-classes"), "-cp", pclJar.toString())) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("package-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, Path.of("package-classes"));
        classPath = pclJar + File.pathSeparator + appJar;

        // Training without the "late" mode: Late is not in the set.
        String cache = Path.of("packages.aot").toAbsolutePath().toString();
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=packages.aotconfig", "poc.pkg.a.Main"))
            .shouldHaveExitValue(0).shouldContain("APP_COMPLETED");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=packages.aotconfig", "-XX:AOTCache=" + cache,
                     "-Xlog:aot+link=info"))
            .shouldHaveExitValue(0)
            .shouldContain("wrote 5 class(es) for category custom");

        for (String mode : new String[] {"", "late"}) {
            System.out.println("CASE: Package objects and properties, mode '" + mode + "'");
            OutputAnalyzer ordinary = run(cache, "off", mode);
            ordinary.shouldHaveExitValue(0)
                    .shouldContain("PRELOADED_BEFORE_USE A1=false B1=false Top=false")
                    .shouldContain("EARLY_PKG defined a=true b=false unnamed=false")
                    .shouldContain("APP_COMPLETED");
            OutputAnalyzer published = run(cache, "on", mode);
            published.shouldHaveExitValue(0)
                     .shouldContain("Bound 5 AOT-linked class(es) in the custom system class loader")
                     .shouldContain("PRELOADED_BEFORE_USE A1=false B1=false Top=false")
                     // packages of all published classes are defined at publication, the unnamed one is not
                     .shouldContain("EARLY_PKG defined a=true b=true unnamed=false")
                     // poc.pkg.a (Main, A1, A2) and poc.pkg.b once each, at the binding; Top (unnamed package)
                     // has no Package, Class.getPackage() handles it as before.
                     .shouldContain("Defined the packages of the AOT-linked classes in the custom system class loader (2 call(s))")
                     .shouldContain("RESULT=9")
                     .shouldContain("APP_COMPLETED");
            // the packages are defined at the binding, before the first class of the set is installed
            String out = published.getStdout();
            int packagesDefined = out.indexOf("Defined the packages of the AOT-linked classes");
            int firstInstall = out.indexOf("[aot,load] custom ");
            if (packagesDefined < 0 || firstInstall < 0 || packagesDefined > firstInstall
                || packagesDefined < out.indexOf("Binding 5 AOT-linked class(es)")) {
                throw new RuntimeException("Packages are not defined between the binding and the first install: "
                                           + packagesDefined + " / " + firstInstall);
            }
            List<String> expected = packageLines(ordinary);
            List<String> actual = packageLines(published);
            if (!expected.equals(actual)) {
                throw new RuntimeException("Package lines differ from ordinary loading:\n ordinary:  " + expected
                                           + "\n published: " + actual);
            }
            for (String c : mode.isEmpty() ? new String[] {"poc.pkg.a.Main", "poc.pkg.a.A1", "poc.pkg.a.A2"}
                                           : new String[] {"poc.pkg.a.Main", "poc.pkg.a.A1", "poc.pkg.a.A2", "poc.pkg.a.Late"}) {
                published.shouldMatch("PKG " + c.replace(".", "\\.") + " name=poc\\.pkg\\.a .* sealed=false sameAsMain=true"
                                      + " sameAsDefined=true loaderOk=true");
            }
            published.shouldMatch("PKG poc\\.pkg\\.b\\.B1 name=poc\\.pkg\\.b .* sameAsMain=false sameAsDefined=true loaderOk=true")
                     .shouldMatch("PKG Top name= .* sameAsMain=false sameAsDefined=true loaderOk=true");
        }
    }

    static List<String> packageLines(OutputAnalyzer out) {
        return out.getStdout().lines().filter(l -> l.startsWith("PKG ")).toList();
    }

    static OutputAnalyzer run(String cache, String aotMode, String appMode) throws Exception {
        List<String> extra = new ArrayList<>(List.of("-XX:AOTMode=" + aotMode, "-XX:AOTCache=" + cache,
                                                     "-Xlog:aot=debug,aot+load=info", "poc.pkg.a.Main"));
        if (!appMode.isEmpty()) {
            extra.add(appMode);
        }
        return java(extra).shouldNotContain("A fatal error has been detected");
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
            "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=" + LOADER,
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }
}
