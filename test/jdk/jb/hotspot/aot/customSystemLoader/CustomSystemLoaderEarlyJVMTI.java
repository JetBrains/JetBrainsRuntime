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
 * @summary JBR-10798: Early JVMTI agents reject incompatible AOT caches and preserve the public custom system loader
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.flagless
 * @library /test/lib /test/jdk/jb/hotspot/aot/customSystemLoader/test-classes
 * @build CustomSystemLoaderEarlyJVMTI CustomSystemLoaderFallbackApp jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/native CustomSystemLoaderEarlyJVMTI
 * @run main/native CustomSystemLoaderEarlyJVMTI compact
 */

import java.nio.file.Files;
import java.nio.file.Path;

import jdk.test.lib.Utils;
import jdk.test.lib.cds.CDSAppTester;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.whitebox.WhiteBox;

public class CustomSystemLoaderEarlyJVMTI {
    private static boolean compact;
    private static final String LOADER = "CustomSystemLoaderFallbackApp$SystemLoader";
    private static final String APP = "CustomSystemLoaderEarlyJVMTI$App";

    public static void main(String[] args) throws Exception {
        compact = args.length == 1 && args[0].equals("compact");
        ClassFileInstaller.writeJar("app.jar", APP, "CustomSystemLoaderFallbackApp", LOADER,
            "CustomSystemLoaderFallbackApp$AlternateSystemLoader", "CustomSystemLoaderFallbackApp$CustomLoader");
        Path library = Path.of(Utils.TEST_NATIVE_PATH,
                               System.mapLibraryName("CustomSystemLoaderEarlyJVMTI")).toAbsolutePath();
        if (!Files.isRegularFile(library)) throw new AssertionError("Agent library missing: " + library);
        Tester tester = new Tester();
        tester.runAOTAssemblyWorkflow();
        if (!Files.isRegularFile(Path.of(tester.aotCacheFile())) || Files.size(Path.of(tester.aotCacheFile())) == 0) {
            throw new AssertionError("AOT cache was not created");
        }
        tester.agentMode = "passive";
        String passive = "-agentpath:" + library + "=passive";
        System.out.println("CASE: passive native agent, AOT on");
        checkApplication(tester.productionRun(new String[] {passive}), "passive", true)
            .shouldContain("Using AOT-linked classes: true");
        System.out.println("CASE: passive native agent, AOT off");
        checkApplication(tester.productionRun(new String[] {passive, "-XX:AOTMode=off"}), "passive", false);

        tester.agentMode = "vmstart_find";
        String vmstartFind = "-agentpath:" + library + "=vmstart_find";
        for (String aotMode : new String[] {"off", "on"}) {
            System.out.println("CASE: VMStart FindClass, AOT " + aotMode);
            OutputAnalyzer out = checkApplication(
                tester.productionRun(new String[] {vmstartFind, "-XX:AOTMode=" + aotMode}),
                "vmstart_find", aotMode.equals("on"))
                .shouldContain("VMSTART_APPLICATION_ABSENT")
                .shouldNotContain("VMSTART_APPLICATION_FOUND");
            if (aotMode.equals("on")) {
                out.shouldContain("Using AOT-linked classes: true")
                    .shouldContain("full module graph: enabled");
            }
        }

        for (String mode : new String[] {"hook", "early_hook", "early_start"}) {
            tester.agentMode = mode;
            String agent = "-agentpath:" + library + "=" + mode;
            String diagnostic = switch (mode) {
                case "hook" -> "It cannot be used when JVMTI ClassFileLoadHook is in use.";
                case "early_hook" -> "CDS is disabled because early JVMTI ClassFileLoadHook is in use.";
                case "early_start" -> "It cannot be used when JVMTI early vm start is in use.";
                default -> throw new AssertionError(mode);
            };
            System.out.println("CASE: " + mode + ", required AOT cache");
            tester.setCheckExitValue(false);
            tester.productionRun(new String[] {agent})
                .shouldHaveExitValue(1)
                .shouldContain("AGENT_READY=" + mode)
                .shouldContain(diagnostic)
                .shouldContain("Unable to use AOT cache.")
                .shouldNotContain("EARLY_AGENT_APP_COMPLETED")
                .shouldNotContain("VMINIT_FIND_CLASS_PUBLIC_LOADER_OK")
                .shouldNotContain("AGENT_ERROR")
                .shouldNotContain("A fatal error has been detected");
            tester.setCheckExitValue(true);
            System.out.println("CASE: " + mode + ", automatic fallback");
            checkApplication(tester.productionRun(new String[] {agent, "-XX:AOTMode=auto"}), mode, false)
                .shouldContain(diagnostic)
                .shouldNotContain("Using AOT-linked classes: true");
            System.out.println("CASE: " + mode + ", AOT off");
            checkApplication(tester.productionRun(new String[] {agent, "-XX:AOTMode=off"}), mode, false);
        }
    }

    private static OutputAnalyzer checkApplication(OutputAnalyzer out, String mode, boolean sharing) {
        out.shouldHaveExitValue(0)
            .shouldContain("AGENT_READY=" + mode)
            .shouldContain("VMSTART_CALLBACK=" + mode)
            .shouldContain("VMINIT_FIND_CLASS_PUBLIC_LOADER_OK")
            .shouldContain("MAIN_DEFINITIONS=1")
            .shouldContain("SHARING=" + sharing)
            .shouldContain("APP_SHARED=" + sharing)
            .shouldContain("EARLY_AGENT_APP_COMPLETED")
            .shouldNotContain("AGENT_ERROR")
            .shouldNotContain("WARNING in native method")
            .shouldNotContain("A fatal error has been detected");
        if (mode.equals("hook") || mode.equals("early_hook")) {
            out.shouldContain("APPLICATION_CLASS_HOOK_PUBLIC_LOADER_OK");
        }
        return out;
    }

    public static class App {
        public static void main(String[] args) {
            ClassLoader system = ClassLoader.getSystemClassLoader();
            if (!system.getClass().getName().equals(LOADER) || App.class.getClassLoader() != system ||
                Thread.currentThread().getContextClassLoader() != system) {
                throw new AssertionError("Unexpected public system/application/context loader");
            }
            if (!args[0].equals("training")) {
                boolean hooks = args[0].equals("hook") || args[0].equals("early_hook");
                if (!Boolean.getBoolean("test.native.agent.vminit") ||
                    !Boolean.getBoolean("test.native.agent.vmstart") ||
                    Boolean.getBoolean("test.native.agent.hook") != hooks ||
                    Boolean.getBoolean("test.native.agent.primordial") != args[0].equals("early_hook")) {
                    throw new AssertionError("Native callbacks or public loader checks did not complete");
                }
            }
            int count = WhiteBox.getWhiteBox().countAliveClasses(APP);
            if (count != 1) throw new AssertionError("Duplicate application class: " + count);
            System.out.println("MAIN_DEFINITIONS=" + count);
            System.out.println("SHARING=" + WhiteBox.getWhiteBox().isSharingEnabled());
            System.out.println("APP_SHARED=" + WhiteBox.getWhiteBox().isSharedClass(App.class));
            System.out.println("EARLY_AGENT_APP_COMPLETED");
        }
    }

    private static class Tester extends CDSAppTester {
        String agentMode = "passive";

        Tester() {
            super("custom-system-early-jvmti" + (compact ? "-coh" : ""));
            useWhiteBox(ClassFileInstaller.getJarPath("WhiteBox.jar"));
        }

        @Override public String classpath(RunMode mode) { return ClassFileInstaller.getJarPath("app.jar"); }

        @Override public String[] vmArgs(RunMode mode) {
            return new String[] {"-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
                "-Djava.system.class.loader=" + LOADER,
                "-XX:" + (compact ? "+" : "-") + "UseCompactObjectHeaders",
                "-XX:-CreateCoredumpOnCrash", "-XX:ErrorFile=early-agent-hs_err_pid%p.log",
                "-Xcheck:jni", "-Xlog:aot=info,cds=info"};
        }

        @Override public String[] appCommandLine(RunMode mode) {
            return new String[] {APP, mode == RunMode.PRODUCTION ? agentMode : "training"};
        }

        @Override public void checkExecution(OutputAnalyzer out, RunMode mode) {
            if (mode == RunMode.TRAINING) {
                out.shouldHaveExitValue(0).shouldContain("EARLY_AGENT_APP_COMPLETED").shouldContain("SHARING=false");
            }
        }
    }
}
