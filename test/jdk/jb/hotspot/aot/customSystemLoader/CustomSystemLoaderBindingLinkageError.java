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
 * @summary JBR-10798: a LinkageError while looking up the binding method of the system loader (here
 *          NoClassDefFoundError from Class.getMethod) declines the binding; the VM starts as without the cache.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.flagless
 * @library /test/lib
 * @run driver CustomSystemLoaderBindingLinkageError
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;

public class CustomSystemLoaderBindingLinkageError {
    public static void main(String[] args) throws Exception {
        Path classes = Path.of("le-classes");
        if (!CompilerUtils.compile(Path.of(System.getProperty("test.src"), "binding-linkage-app"), classes)) {
            throw new RuntimeException("Compilation failed");
        }
        Files.delete(classes.resolve("poc/le/Missing.class"));
        Path jar = Path.of("le.jar").toAbsolutePath();
        JarUtils.createJarFile(jar, classes);

        System.out.println("CASE: training");
        run(jar, "-XX:AOTMode=record", "-XX:AOTConfiguration=le.aotconfig")
            .shouldHaveExitValue(0)
            .shouldContain("Custom system class loader descriptor not recorded: the binding method could not be resolved: "
                           + "java.lang.NoClassDefFoundError: poc/le/Missing")
            .shouldContain("LE_MAIN loader=poc.le.BadLoader")
            .shouldNotContain("Error occurred during initialization of VM");
        System.out.println("CASE: without the cache (reference)");
        run(jar, "-XX:AOTMode=off").shouldHaveExitValue(0).shouldContain("LE_MAIN loader=poc.le.BadLoader");
    }

    static OutputAnalyzer run(Path jar, String... mode) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
            "-XX:+AOTLinkCustomSystemLoaderClasses", "-Djava.system.class.loader=poc.le.BadLoader",
            "-cp", jar.toString(), "-Xlog:aot=info"));
        options.addAll(List.of(mode));
        options.add("poc.le.Main");
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }
}
