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
 * @summary Use the platform encoding for class paths with non-ASCII and supplementary characters.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTSearchEntryEncoding
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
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
public class PathClassLoaderAOTSearchEntryEncoding {
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        if (!"UTF-8".equalsIgnoreCase(System.getProperty("sun.jnu.encoding"))) {
            throw new SkippedException("sun.jnu.encoding is " + System.getProperty("sun.jnu.encoding") + ", not UTF-8");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "lazy-app");
        Path appClasses = Path.of("lazy-classes");
        if (!CompilerUtils.compile(src.resolve("src"), appClasses, "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        // Cyrillic letters (BMP: the same bytes in UTF-8 and modified UTF-8), then U+1F600 (outside the BMP: 4 bytes in
        // UTF-8, a surrogate pair of 3 bytes each in modified UTF-8)
        for (String dir : List.of("кириллица",
                                  "кириллица-😀")) {
            if (Platform.isDebugBuild() && dir.codePoints().anyMatch(Character::isSupplementaryCodePoint)) {
                // A debug VM started with such a class path fails assert(strcmp(value, system_value) == 0) in
                // PerfDataManager (perfData.cpp), before any code of the set runs: java.class.path in modified UTF-8
                // differs from the command line bytes for a supplementary character.
                System.out.println("CASE: application JAR in '" + dir + "': skipped on a debug build");
                continue;
            }
            System.out.println("CASE: application JAR in '" + dir + "'");
            Path appJar = Path.of(dir, "lazy-app.jar").toAbsolutePath();
            Files.createDirectories(appJar.getParent());
            JarUtils.createJarFile(appJar, appClasses);
            classPath = pclJar + File.pathSeparator + appJar;
            String name = dir.length() > 9 ? "nonbmp" : "cyrillic";
            String cache = Path.of(name + ".aot").toAbsolutePath().toString();

            java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=" + name + ".aotconfig", "-Xlog:aot=info",
                         "poc.lazy.LazyApp", "training"))
                .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training")
                .shouldContain("Recorded the custom system class loader descriptor (2 search entries)");
            java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=" + name + "-reset.aotconfig", "-Xlog:aot=info",
                         "poc.lazy.LazyApp", "resetsame"))
                .shouldHaveExitValue(0).shouldContain("RESET_SAME [").shouldContain(dir)
                .shouldContain("Recorded the custom system class loader descriptor (2 search entries)")
                .shouldNotContain("descriptor invalidated");
            java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=" + name + ".aotconfig", "-XX:AOTCache=" + cache, "-Xlog:aot+link=info"))
                .shouldHaveExitValue(0).shouldContain("wrote 10 class(es) for category custom")
                .shouldNotContain("cannot AOT-link");
            java(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache,
                         "-Xlog:aot=info", "poc.lazy.LazyApp", "basic"))
                .shouldHaveExitValue(0)
                .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
                .shouldContain("BASIC id=sub:base shared=true/true loaderOk=true")
                .shouldContain("LAZY_APP_COMPLETED basic");
        }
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
