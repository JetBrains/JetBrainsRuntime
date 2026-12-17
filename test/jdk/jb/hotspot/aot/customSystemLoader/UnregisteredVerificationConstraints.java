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
 * @summary The verification constraints of a class of a custom (unregistered) loader must be checked
 *          when the class comes from an AOT cache: same bytes, but a dependent type changed at replay
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.flagless
 * @library /test/lib
 * @run main/othervm UnregisteredVerificationConstraints
 */

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;

// vgap.Checked.make() returns a vgap.Derived as vgap.Base, so its verification records the
// constraint "Derived must be subclass of Base". At replay, the custom loader finds a different
// vgap.Derived (not a subclass of Base) first, while Checked and Base keep their bytes and come
// from the AOT cache. Linking Checked must fail exactly as without the cache.
public class UnregisteredVerificationConstraints {
    public static void main(String[] args) throws Exception {
        Path src = Path.of(System.getProperty("test.src"), "unregistered-verification-app");
        Path lib = jar(src.resolve("lib"), "lib");
        Path replacement = jar(src.resolve("replacement"), "replacement");
        Path app = jar(src.resolve("app"), "app");

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=v.aotconfig",
                     "-Xlog:aot+verification=trace", "VApp", lib.toString()))
            .shouldHaveExitValue(0)
            .shouldContain("add_verification_constraint: vgap.Checked: vgap.Derived must be subclass of vgap.Base")
            .shouldContain("CHECKED_RAN class=vgap.Derived instanceofBase=true");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=v.aotconfig", "-XX:AOTCache=v.aot"))
            .shouldHaveExitValue(0);

        System.out.println("CASE: no AOT cache, replaced Derived");
        java(List.of("-XX:AOTMode=off", "VApp", replacement.toString(), lib.toString()))
            .shouldHaveExitValue(0)
            .shouldContain("CHECK_FAILED java.lang.VerifyError: Bad return type")
            .shouldNotContain("CHECKED_RAN");

        System.out.println("CASE: AOT cache, unchanged classes");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=v.aot", "-Xlog:class+load=info", "VApp", lib.toString()))
            .shouldHaveExitValue(0)
            .shouldContain("vgap.Checked source: shared objects file")
            .shouldContain("CHECKED_RAN class=vgap.Derived instanceofBase=true");

        System.out.println("CASE: AOT cache, replaced Derived");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=v.aot", "-Xlog:class+load=info,aot+verification=trace",
                     "VApp", replacement.toString(), lib.toString()))
            .shouldHaveExitValue(0)
            .shouldContain("vgap.Checked source: shared objects file")
            .shouldMatch("vgap.Derived source: .*replacement.jar")
            .shouldContain("check_verification_constraint: vgap.Checked: vgap.Derived must be subclass of vgap.Base")
            .shouldContain("CHECK_FAILED java.lang.VerifyError")
            .shouldNotContain("CHECKED_RAN");
    }

    static Path jar(Path sources, String name) throws Exception {
        Path classes = Path.of(name + "-classes");
        if (!CompilerUtils.compile(sources, classes)) {
            throw new RuntimeException("Compilation failed: " + name);
        }
        Path jar = Path.of(name + ".jar").toAbsolutePath();
        JarUtils.createJarFile(jar, classes);
        return jar;
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of("-cp", Path.of("app.jar").toAbsolutePath().toString()));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }
}
