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
 * @summary JBR-10798: Live JVMTI append and a Java agent must use the custom public system loader with AOT
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.flagless
 * @library /test/lib /test/jdk/jb/hotspot/aot/customSystemLoader/test-classes
 * @build CustomSystemLoaderServices CustomSystemLoaderFallbackApp jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run driver CustomSystemLoaderServices
 * @run driver CustomSystemLoaderServices compact
 */

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.ClassFileTransformer;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;

import jdk.test.lib.cds.CDSAppTester;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.whitebox.WhiteBox;

public class CustomSystemLoaderServices {
    private static boolean compact;
    private static final String LOADER = "CustomSystemLoaderFallbackApp$SystemLoader";
    private static final String APP = "CustomSystemLoaderServices$App";
    private static final String AGENT = "CustomSystemLoaderServices$Agent";
    private static final String PAYLOAD = "CustomSystemLoaderServices$Payload";

    public static void main(String[] args) throws Exception {
        compact = args.length == 1 && args[0].equals("compact");
        ClassFileInstaller.writeJar("app.jar", APP, "CustomSystemLoaderFallbackApp", LOADER,
            "CustomSystemLoaderFallbackApp$AlternateSystemLoader", "CustomSystemLoaderFallbackApp$CustomLoader");
        ClassFileInstaller.writeJar("payload.jar", PAYLOAD);
        ClassFileInstaller.writeJar("agent.jar", ClassFileInstaller.Manifest.fromString(
            "Manifest-Version: 1.0\nPremain-Class: " + AGENT + "\n\n"), AGENT,
            "CustomSystemLoaderServices$Transformer");
        Tester tester = new Tester();
        tester.runAOTAssemblyWorkflow();
        Path cache = Path.of(tester.aotCacheFile());
        if (!Files.isRegularFile(cache) || Files.size(cache) == 0) {
            throw new AssertionError("AOT cache was not created");
        }
        String agent = "-javaagent:" + ClassFileInstaller.getJarPath("agent.jar") + "=" +
                       ClassFileInstaller.getJarPath("payload.jar");
        for (String action : new String[] {"live", "agent"}) {
            tester.action = action;
            String[] agentOptions = action.equals("agent") ? new String[] {agent} : new String[0];
            System.out.println("CASE: " + action + ", AOT on");
            checkApplication(tester.productionRun(agentOptions), action, true)
                .shouldContain("Using AOT-linked classes: true");
            System.out.println("CASE: " + action + ", AOT off");
            checkApplication(tester.productionRun(action.equals("agent")
                ? new String[] {agent, "-XX:AOTMode=off"} : new String[] {"-XX:AOTMode=off"}), action, false);
            System.out.println("CASE: " + action + ", automatic fallback without opt-in");
            checkApplication(tester.productionRun(action.equals("agent")
                ? new String[] {agent, "-XX:AOTMode=auto", "-XX:-AOTAllowCustomSystemClassLoader"}
                : new String[] {"-XX:AOTMode=auto", "-XX:-AOTAllowCustomSystemClassLoader"}), action, false)
                .shouldContain("It cannot be used when the java.system.class.loader property is specified.");
        }
        tester.action = "agent";
        for (String mode : new String[] {"on", "off"}) {
            System.out.println("CASE: transforming agent, AOT " + mode);
            checkApplication(tester.productionRun(new String[] {agent,
                "-Dtest.services.transform=true", "-Dtest.services.expected.marker=services-modified",
                "-XX:AOTMode=" + mode}), "agent", mode.equals("on"))
                .shouldContain("AGENT_TRANSFORMED_APPLICATION")
                .shouldContain("APPLICATION_MARKER=services-modified")
                .shouldContain("APP_SHARED=false");
        }
    }

    private static OutputAnalyzer checkApplication(OutputAnalyzer out, String action, boolean sharing) {
        out.shouldHaveExitValue(0)
            .shouldContain("SERVICES_OK=" + action)
            .shouldContain("PAYLOAD_PUBLIC_SYSTEM_LOADER_OK")
            .shouldContain("APPEND_CUSTOM_SYSTEM_LOADER=")
            .shouldContain("MAIN_DEFINITIONS=1")
            .shouldContain("SHARING=" + sharing)
            .shouldNotContain("WARNING in native method")
            .shouldNotContain("A fatal error has been detected");
        if (action.equals("agent")) {
            out.shouldContain("AGENT_PUBLIC_SYSTEM_LOADER_OK");
        }
        return out;
    }

    public static class Agent {
        public static void premain(String path, Instrumentation instrumentation) throws Exception {
            if (Agent.class.getClassLoader() != ClassLoader.getSystemClassLoader()) {
                throw new AssertionError("Agent was not defined by the public system loader");
            }
            if (Boolean.getBoolean("test.services.transform")) {
                instrumentation.addTransformer(new Transformer());
            }
            instrumentation.appendToSystemClassLoaderSearch(new JarFile(path));
            System.setProperty("test.custom.system.agent.ready", "true");
            System.out.println("AGENT_PUBLIC_SYSTEM_LOADER_OK");
        }
    }

    public static class Transformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> redefining,
                                ProtectionDomain domain, byte[] bytes) {
            if (!APP.equals(name)) {
                return null;
            }
            if (loader != ClassLoader.getSystemClassLoader()) {
                throw new AssertionError("Transformer received an incorrect application loader");
            }
            byte[] before = "services-original".getBytes(StandardCharsets.UTF_8);
            byte[] after = "services-modified".getBytes(StandardCharsets.UTF_8);
            byte[] result = bytes.clone();
            int replaced = 0;
            for (int i = 0; i <= bytes.length - before.length; i++) {
                boolean matches = true;
                for (int j = 0; j < before.length; j++) {
                    matches &= bytes[i + j] == before[j];
                }
                if (matches) {
                    System.arraycopy(after, 0, result, i, after.length);
                    replaced++;
                }
            }
            if (replaced != 1) {
                throw new AssertionError("Expected exactly one application marker: " + replaced);
            }
            System.setProperty("test.custom.system.agent.transformed", "true");
            System.out.println("AGENT_TRANSFORMED_APPLICATION");
            return result;
        }
    }

    public static class Payload {
        public static String value() { return "payload"; }
    }

    public static class App {
        public static void main(String[] args) throws Exception {
            ClassLoader system = ClassLoader.getSystemClassLoader();
            if (!system.getClass().getName().equals(LOADER) || App.class.getClassLoader() != system ||
                Thread.currentThread().getContextClassLoader() != system) {
                throw new AssertionError("Unexpected application/system/context loader");
            }
            String action = args[0];
            if (action.equals("live")) {
                expectAbsent(system);
                WhiteBox.getWhiteBox().addToSystemClassLoaderSearch(args[1]);
            } else if (action.equals("agent")) {
                if (!Boolean.getBoolean("test.custom.system.agent.ready")) {
                    throw new AssertionError("Agent premain did not run");
                }
            }
            if (!action.equals("training")) {
                Class<?> payload = Class.forName(PAYLOAD, true, system);
                if (payload.getClassLoader() != system ||
                    !payload.getMethod("value").invoke(null).equals("payload")) {
                    throw new AssertionError("Appended payload has an incorrect defining loader or value");
                }
                expectAbsent(system.getClass().getClassLoader());
                if (WhiteBox.getWhiteBox().countAliveClasses(PAYLOAD) != 1) {
                    throw new AssertionError("Duplicate appended payload class");
                }
                System.out.println("PAYLOAD_PUBLIC_SYSTEM_LOADER_OK");
            }
            String marker = marker();
            if (!marker.equals(System.getProperty("test.services.expected.marker", "services-original"))) {
                throw new AssertionError("Application transformation was not applied: " + marker);
            }
            if (Boolean.getBoolean("test.services.transform") &&
                !Boolean.getBoolean("test.custom.system.agent.transformed")) {
                throw new AssertionError("Application transformer was not invoked");
            }
            System.out.println("APPLICATION_MARKER=" + marker);
            System.out.println("APP_SHARED=" + WhiteBox.getWhiteBox().isSharedClass(App.class));
            int count = WhiteBox.getWhiteBox().countAliveClasses(APP);
            if (count != 1) {
                throw new AssertionError("Duplicate main class: " + count);
            }
            System.out.println("MAIN_DEFINITIONS=" + count);
            System.out.println("SHARING=" + WhiteBox.getWhiteBox().isSharingEnabled());
            System.out.println("SERVICES_OK=" + action);
        }

        private static String marker() { return "services-original"; }

        private static void expectAbsent(ClassLoader loader) throws Exception {
            try {
                Class.forName(PAYLOAD, false, loader);
                throw new AssertionError("Payload unexpectedly visible to " + loader);
            } catch (ClassNotFoundException expected) {
            }
        }
    }

    private static class Tester extends CDSAppTester {
        String action = "live";

        Tester() {
            super("custom-system-services" + (compact ? "-coh" : ""));
            useWhiteBox(ClassFileInstaller.getJarPath("WhiteBox.jar"));
        }

        @Override public String classpath(RunMode mode) {
            return ClassFileInstaller.getJarPath("app.jar") + File.pathSeparator +
                   ClassFileInstaller.getJarPath("agent.jar");
        }

        @Override public String[] vmArgs(RunMode mode) {
            return new String[] {"-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
                "-Djava.system.class.loader=" + LOADER,
                "-XX:" + (compact ? "+" : "-") + "UseCompactObjectHeaders",
                "--add-modules=java.instrument", "-Xcheck:jni", "-Xlog:aot=info,cds=info"};
        }

        @Override public String[] appCommandLine(RunMode mode) {
            return new String[] {APP, mode == RunMode.PRODUCTION ? action : "training",
                                 ClassFileInstaller.getJarPath("payload.jar")};
        }

        @Override public void checkExecution(OutputAnalyzer out, RunMode mode) {
            if (mode == RunMode.TRAINING) {
                out.shouldHaveExitValue(0).shouldContain("SERVICES_OK=training").shouldContain("SHARING=false");
            }
        }
    }
}
