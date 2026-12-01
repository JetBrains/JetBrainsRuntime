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
 * @summary JBR-10798: Keep custom bootstrap indy sites at runtime while preserving JDK and application AOT indy linking
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.flagless
 * @library /test/lib /test/jdk/jb/hotspot/aot/customSystemLoader/test-classes
 * @build CustomBootIndyFallback CustomBootIndyProvider jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar provider.jar CustomBootIndyProvider
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar app.jar
 *                 CustomBootIndyFallback$Loader CustomBootIndyFallback$App
 * @run driver CustomBootIndyFallback
 * @run driver CustomBootIndyFallback compact
 */

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.File;
import java.util.function.Supplier;

import jdk.test.lib.cds.CDSAppTester;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.whitebox.WhiteBox;

public class CustomBootIndyFallback {
    private static boolean compactHeaders;

    public static void main(String[] args) throws Exception {
        compactHeaders = args.length == 1 && args[0].equals("compact");
        Tester tester = new Tester();
        tester.runAOTAssemblyWorkflow();
        Path cache = Path.of(tester.aotCacheFile());
        if (!Files.isRegularFile(cache) || Files.size(cache) == 0) {
            throw new AssertionError("AOT cache was not created");
        }
        checkApplication(tester.productionRun(), "production", true)
            .shouldContain("Using AOT-linked classes: true");
        new OutputAnalyzer(Files.readString(Path.of(tester.aotCacheFile() + ".log")), "")
            .shouldMatch("Skipping CustomBootIndyProvider\\$\\$Lambda[^\\r\\n]*: Unreferenced hidden class")
            .shouldMatch("klasses\\[[^\\r\\n]*CustomBootIndyFallback\\$App\\$\\$Lambda")
            .shouldNotMatch("klasses\\[[^\\r\\n]*CustomBootIndyProvider\\$\\$Lambda");
        checkApplication(tester.productionRun(new String[] {"-XX:AOTMode=off"}), "production", false);
    }

    private static OutputAnalyzer checkApplication(OutputAnalyzer out, String phase, boolean sharing) {
        return out.shouldHaveExitValue(0)
            .shouldContain("BOOT_PROVIDER_CONSTRUCTED")
            .shouldContain("INDY_LINKING=true")
            .shouldContain("BOOT_SUPPLIER=bootstrap")
            .shouldContain("BOOT_LAMBDA_SHARED=false")
            .shouldContain("APP_LAMBDA_SHARED=" + sharing)
            .shouldContain("APP_SUPPLIER=" + phase)
            .shouldContain("BOOT_INDY_PROBE_COMPLETED");
    }

    public static class Loader extends ClassLoader {
        public Loader(ClassLoader parent) { super(parent); }
    }

    public static class App {
        private static final Supplier<String> APP_VALUE = () -> System.getProperty("test.boot.indy.phase");

        public static void main(String[] args) {
            FileSystems.getDefault();
            if (!Boolean.getBoolean("test.boot.provider.constructed") ||
                CustomBootIndyProvider.class.getClassLoader() != null ||
                CustomBootIndyProvider.class.getModule().isNamed()) {
                throw new AssertionError("Provider must initialize in the bootstrap unnamed module");
            }
            ClassLoader system = ClassLoader.getSystemClassLoader();
            if (!system.getClass().getName().equals(Loader.class.getName()) ||
                App.class.getClassLoader() != system.getParent() ||
                Thread.currentThread().getContextClassLoader() != system) {
                throw new AssertionError("Unexpected system/application/context loader");
            }
            System.out.println("INDY_LINKING=" + WhiteBox.getWhiteBox().getBooleanVMFlag("AOTInvokeDynamicLinking"));
            System.out.println("BOOT_SUPPLIER=" + CustomBootIndyProvider.value());
            System.out.println("APP_SUPPLIER=" + APP_VALUE.get());
            Class<?> bootLambda = CustomBootIndyProvider.lambdaClass();
            if (!bootLambda.isHidden() || bootLambda.getClassLoader() != null ||
                !APP_VALUE.getClass().isHidden()) {
                throw new AssertionError("Expected hidden bootstrap and application lambda classes");
            }
            System.out.println("BOOT_LAMBDA_SHARED=" + WhiteBox.getWhiteBox().isSharedClass(bootLambda));
            System.out.println("APP_LAMBDA_SHARED=" + WhiteBox.getWhiteBox().isSharedClass(APP_VALUE.getClass()));
            System.out.println("BOOT_INDY_PROBE_COMPLETED");
        }
    }

    private static class Tester extends CDSAppTester {
        Tester() {
            super("custom-boot-indy" + (compactHeaders ? "-coh" : ""));
        }

        @Override public String classpath(RunMode mode) {
            return ClassFileInstaller.getJarPath("app.jar");
        }

        @Override public String[] vmArgs(RunMode mode) {
            return new String[] {
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("provider.jar") +
                    File.pathSeparator + ClassFileInstaller.getJarPath("WhiteBox.jar"),
                "-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
                "-XX:+AOTInvokeDynamicLinking",
                "-XX:" + (compactHeaders ? "+" : "-") + "UseCompactObjectHeaders",
                "-Djava.system.class.loader=CustomBootIndyFallback$Loader",
                "-Djava.nio.file.spi.DefaultFileSystemProvider=CustomBootIndyProvider",
                "-Djava.util.zip.use.nio.for.zip.file.access=true",
                "-Dtest.boot.indy.phase=" + (mode == RunMode.TRAINING ? "training" : "production"),
                "-Xlog:aot=info,aot+resolve=trace"};
        }

        @Override public String[] appCommandLine(RunMode mode) {
            return new String[] {"CustomBootIndyFallback$App"};
        }

        @Override public void checkExecution(OutputAnalyzer out, RunMode mode) {
            if (mode == RunMode.TRAINING) {
                checkApplication(out, "training", false);
            } else if (mode == RunMode.ASSEMBLY) {
                out.shouldContain("BOOT_PROVIDER_CONSTRUCTED")
                   .shouldMatch("reverted indy +CP entry.*CustomBootIndyProvider")
                   .shouldNotMatch("archived indy +CP entry.*CustomBootIndyProvider")
                   .shouldMatch("archived indy +CP entry.*CustomBootIndyFallback\\$App")
                   .shouldMatch("archived indy +CP entry +\\[ *[0-9]+\\]: java/");
            }
        }
    }
}
