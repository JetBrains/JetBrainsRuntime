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
 * @summary JBR-10798: Verify experimental custom system loader option parsing and deferred property checks
 * @requires vm.cds
 * @requires vm.flagless
 * @library /test/lib /test/jdk/jb/hotspot/aot/customSystemLoader/test-classes
 * @build CustomSystemLoaderFallbackApp SimpleCusty jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar app.jar
 *                 CustomSystemLoaderFallbackApp
 *                 CustomSystemLoaderFallbackApp$SystemLoader
 *                 CustomSystemLoaderFallbackApp$CustomLoader
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar custom.jar SimpleCusty
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run driver AOTCustomSystemLoaderOption
 */

import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class AOTCustomSystemLoaderOption {
    private static final String OPTION = "AOTAllowCustomSystemClassLoader";
    private static final String ENABLE = "-XX:+" + OPTION;
    private static final String APP = "CustomSystemLoaderFallbackApp";
    private static final String SYSTEM_LOADER_NAME = APP + "$SystemLoader";
    private static final String SYSTEM_PROPERTY = "-Djava.system.class.loader=";
    private static final String SYSTEM_LOADER = SYSTEM_PROPERTY + SYSTEM_LOADER_NAME;
    private static final String DISABLED_GRAPH =
        "full module graph: disabled due to incompatible property: java.system.class.loader=";

    public static void main(String[] args) throws Exception {
        System.out.println("CASE: option defaults to false");
        runJava("-XX:+UnlockExperimentalVMOptions", "-XX:+PrintFlagsFinal", "-version")
            .shouldHaveExitValue(0)
            .shouldMatch("bool +" + OPTION + " += +false");

        System.out.println("CASE: option requires experimental unlock");
        runJava("-XX:-UnlockExperimentalVMOptions", ENABLE, "-version")
            .shouldHaveExitValue(1)
            .shouldContain(OPTION)
            .shouldContain("is experimental")
            .shouldContain("-XX:+UnlockExperimentalVMOptions");

        checkOrder(false);
        checkOrder(true);

        System.out.println("CASE: only the final system loader property is checked");
        List<String> options = baseOptions();
        options.add("-XX:-" + OPTION);
        String discardedLoader = "not.a.RealSystemLoader";
        options.add(SYSTEM_PROPERTY + discardedLoader);
        options.add(SYSTEM_LOADER);
        checkCustomSystem(runApplication(options))
            .shouldContain(DISABLED_GRAPH + SYSTEM_LOADER_NAME)
            .shouldNotContain(DISABLED_GRAPH + discardedLoader);
    }

    private static void checkOrder(boolean propertyFirst) throws Exception {
        System.out.println("CASE: " + (propertyFirst ? "property before option" : "option before property"));
        List<String> options = baseOptions();
        if (propertyFirst) {
            options.add(SYSTEM_LOADER);
            options.add(ENABLE);
        } else {
            options.add(ENABLE);
            options.add(SYSTEM_LOADER);
        }
        checkCustomSystem(runApplication(options));
    }

    private static List<String> baseOptions() {
        // AOTMode=off must retain its meaning even when the experimental
        // custom system loader option is enabled.
        return new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions",
            "-XX:AOTMode=off",
            "-XX:+UnlockDiagnosticVMOptions",
            "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-Xlog:aot=info,cds=info"));
    }

    private static OutputAnalyzer runApplication(List<String> options) throws Exception {
        options.addAll(List.of("-cp", ClassFileInstaller.getJarPath("app.jar"),
                               APP, ClassFileInstaller.getJarPath("custom.jar"), "custom"));
        return runJava(options.toArray(String[]::new));
    }

    private static OutputAnalyzer checkCustomSystem(OutputAnalyzer out) {
        return out.shouldHaveExitValue(0)
            .shouldContain("APP_LOADER=custom")
            .shouldContain("SHARING=false")
            .shouldContain("APP_SHARED=false")
            .shouldContain("CUSTOM_CLASS_OK")
            .shouldContain("MAIN_COMPLETED");
    }

    private static OutputAnalyzer runJava(String... args) throws Exception {
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(args));
    }
}
