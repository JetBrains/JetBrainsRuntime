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
 * @summary Check how startup JVMTI agents affect AOT classes of the custom system loader.
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=900 PathClassLoaderAOTStartupAgents
 */

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.sun.jdi.Bootstrap;
import com.sun.jdi.Location;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.AttachingConnector;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTStartupAgents {
    static String classPath;
    static String cache;
    static final String APP = "AGENT_APP sub=sub:base sub2=iface";
    static final String CFLH_WITHDRAWAL_WARNING =
        "Loading classes of the AOT-linked custom system loader set from bytes while ClassFileLoadHook is enabled";

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "lazy-app");
        Path appClasses = Path.of("lazy-classes");
        if (!CompilerUtils.compile(src.resolve("src"), appClasses, "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("lazy-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, appClasses);
        Path v2 = Path.of("redef-v2-classes");
        if (!CompilerUtils.compile(src.resolve("redef-v2"), v2, "-cp", appClasses.toString())) {
            throw new RuntimeException("Compilation of the redefined classes failed");
        }
        classPath = pclJar + File.pathSeparator + appJar;
        cache = Path.of("agents.aot").toAbsolutePath().toString();
        String nativePath = System.getProperty("test.nativepath");
        String hookAgent = Path.of(nativePath, System.mapLibraryName("LateClassFileLoadHook")).toAbsolutePath().toString();
        String redefineLib = Path.of(nativePath, System.mapLibraryName("LazyRedefine")).toAbsolutePath().toString();
        String classLoadLib = Path.of(nativePath, System.mapLibraryName("ClassLoadRequest")).toAbsolutePath().toString();

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=agents.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=agents.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);
        List<String> off = List.of("-XX:AOTMode=off");
        List<String> on = List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache);
        List<String> auto = List.of("-XX:AOTMode=auto", "-XX:AOTCache=" + cache);

        for (String hook : List.of("observe", "modify")) {
            String agent = "-agentpath:" + hookAgent + "=onload-" + hook;
            System.out.println("CASE: ClassFileLoadHook enabled at OnLoad (" + hook + "): the cache is refused (upstream)");
            app(off, agent, "agentapp").shouldHaveExitValue(0).shouldContain(APP).shouldContain("CFLH poc/lazy/Sub");
            java(with(on, agent, "agentapp"))
                .shouldHaveExitValue(1)
                .shouldContain("It cannot be used when JVMTI ClassFileLoadHook is in use")
                .shouldContain("Unable to use AOT cache");
            app(auto, agent, "agentapp").shouldHaveExitValue(0).shouldContain(APP).shouldContain("CFLH poc/lazy/Sub")
                .shouldNotContain("Bound 10 AOT-linked class(es)");

            // The only phases that can enable the hook are OnLoad and live (SetEventNotificationMode); in the VMStart
            // callback, i.e. before the binding in initPhase3, it is JVMTI_ERROR_WRONG_PHASE (112). So a hook in use
            // at the binding is one enabled at OnLoad, refused above.
            agent = "-agentpath:" + hookAgent + "=vmstart-" + hook;
            System.out.println("CASE: ClassFileLoadHook enabled in VMStart (" + hook + "): wrong phase, no hook");
            app(off, agent, "agentapp").shouldHaveExitValue(0).shouldContain(APP)
                .shouldContain("AGENT_HOOK_ENABLED vmstart 112").shouldNotContain("CFLH poc/lazy/");
            app(on, agent, "agentapp").shouldHaveExitValue(0).shouldContain(APP)
                .shouldContain("AGENT_HOOK_ENABLED vmstart 112").shouldNotContain("CFLH poc/lazy/")
                .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader");

            agent = "-agentpath:" + hookAgent + "=vminit-" + hook;
            System.out.println("CASE: ClassFileLoadHook enabled in VMInit (" + hook + "): classes requested after VMInit load through the hook");
            app(off, agent, "agentapp").shouldHaveExitValue(0).shouldContain(APP).shouldContain("CFLH poc/lazy/Sub")
                .shouldNotContain(CFLH_WITHDRAWAL_WARNING);
            OutputAnalyzer o = app(on, agent, "agentapp").shouldHaveExitValue(0)
                .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
                .shouldContain("AGENT_HOOK_ENABLED vminit 0")
                .shouldContain("CFLH poc/lazy/Sub")
                .shouldContain(APP);
            o.shouldContain(APP + " alive=1 state=0x4")
             .shouldContain("Withdrawn AOT-linked class poc.lazy.Base of the custom system class loader: ClassFileLoadHook is enabled");
            long warnings = o.getOutput().lines().filter(line -> line.contains(CFLH_WITHDRAWAL_WARNING)).count();
            if (warnings != 1) {
                throw new RuntimeException("Expected one ClassFileLoadHook withdrawal warning, got " + warnings);
            }
        }

        System.out.println("CASE: the ClassLoad callback of Base requests its subtype Sub2 on the same thread");
        String requestAgent = "-agentpath:" + classLoadLib + "=poc/lazy/Base:poc.lazy.Sub2";
        for (List<String> mode : List.of(off, on)) {
            OutputAnalyzer o = app(mode, requestAgent, "classloadreq").shouldHaveExitValue(0)
                .shouldContain("CLASSLOAD_REQUEST poc.lazy.Sub2 class")
                .shouldNotContain("CLASSLOAD_REQUEST poc.lazy.Sub2 exception");
            if (mode == on) {
                o.shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
                 // state (READY << 8) | init state (loaded): both installed, neither linked
                 .shouldContain("CLASSLOADREQ Base alive=1 state=0x201 Sub2 alive=1 state=0x201");
            }
        }

        System.out.println("CASE: an exception in ClassLoad leaves the class installed");
        String throwingAgent = "-agentpath:" + classLoadLib + "=poc/lazy/Base:throw";
        app(off, throwingAgent, "classloadthrow").shouldHaveExitValue(0)
            .shouldContain("CLASSLOAD_THROW java.lang.IllegalStateException: ClassLoad callback failed")
            .shouldContain("CLASSLOAD_RETAINED shared=false alive=1 state=0xffffffff")
            .shouldContain("CLASSLOAD_AFTER_GC shared=false use=base");
        app(on, throwingAgent, "classloadthrow").shouldHaveExitValue(0)
            .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
            .shouldContain("CLASSLOAD_THROW java.lang.IllegalStateException: ClassLoad callback failed")
            .shouldContain("CLASSLOAD_RETAINED shared=true alive=1 state=0x201")
            .shouldContain("CLASSLOAD_AFTER_GC shared=true use=base");

        System.out.println("CASE: an agent with redefine/retransform at startup: the set is used, a redefinition before "
                           + "an install is seen");
        String redefAgent = "-agentpath:" + redefineLib;
        List<String> redef = List.of("redef", redefineLib, "base", v2.toAbsolutePath().toString());
        appArgs(off, redefAgent, redef).shouldHaveExitValue(0).shouldContain("SUB sub:base2");
        appArgs(on, redefAgent, redef).shouldHaveExitValue(0)
            .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
            .shouldContain("SUB sub:base2").shouldContain("MID sub:base2").shouldContain("OLD Sub 0x0 Sub2 0x0 Mid 0x0");

        // Upstream refuses an AOT cache with AOT-linked classes under a JDWP agent (FileMapInfo::validate_aot_class_linking):
        // AOTMode=on exits, AOTMode=auto runs without the cache, so the debugger sees ordinary loading in both off and auto.
        System.out.println("CASE: JDWP, a breakpoint in Sub.id() (a class of the set), then continued");
        String jdwpRefusal = "has aot-linked classes. It cannot be used with JDWP agent";
        java(with(on, "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0", "jdwp"))
            .shouldHaveExitValue(1).shouldContain(jdwpRefusal).shouldNotContain("AOT-linked class(es) in the custom system class loader");
        for (List<String> mode : List.of(off, auto)) {
            String out = debug(mode);
            if (!out.contains("JDWP sub:base alive=1 state=0xffffffff")) {
                throw new RuntimeException("application output missing: " + out);
            }
            if (out.contains("AOT-linked class(es) in the custom system class loader")
                || (mode == auto && !out.contains(jdwpRefusal))) {
                throw new RuntimeException("expected the upstream JDWP refusal and no SYSTEM set: " + out);
            }
        }

        System.out.println("CASE: -XX:+AllowEnhancedClassRedefinition: the lazy installation is declined");
        String reason = "lazy installation is not supported with -XX:+AllowEnhancedClassRedefinition";
        java(with(on, "-XX:+AllowEnhancedClassRedefinition", "agentapp"))
            .shouldHaveExitValue(1)
            .shouldContain("Unable to publish AOT-linked classes for the custom system class loader: " + reason)
            .shouldContain("Unable to use AOT cache.");
        app(auto, "-XX:+AllowEnhancedClassRedefinition", "agentapp").shouldHaveExitValue(0)
            .shouldContain("Not publishing AOT-linked classes for the custom system class loader: " + reason)
            .shouldContain(APP + " alive=1 state=0xffffffff");            // ordinary loading: no set published
        app(off, "-XX:+AllowEnhancedClassRedefinition", "agentapp").shouldHaveExitValue(0).shouldContain(APP);

        // The other way to enable it: -XX:HotswapAgent (Arguments::setup_hotswap_agent, at argument parsing; nothing
        // sets the flag after the binding). It also adds --add-opens, so a cache built without them is refused by the
        // module check (upstream). It is skipped when dumping, so an assembly of a configuration trained with it sees
        // other module options: the assembly runs without the full module graph and links no AOT classes (it used
        // to crash in the CP cleanup of the custom classes). With the opens given explicitly, the modules match and
        // the lazy installation is declined as above.
        System.out.println("CASE: -XX:HotswapAgent=core: the cache is refused by the module check or the lazy installation declined");
        java(with(on, "-XX:HotswapAgent=core", "agentapp")).shouldHaveExitValue(1)
            .shouldContain("Mismatched values for property jdk.module.addopens")
            .shouldContain("Unable to use AOT cache.");
        java(List.of("-XX:HotswapAgent=core", "-XX:AOTMode=record", "-XX:AOTConfiguration=agents-ha.aotconfig",
                     "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:HotswapAgent=core", "-XX:AOTMode=create", "-XX:AOTConfiguration=agents-ha.aotconfig",
                     "-XX:AOTCache=agents-ha.aot"))
            .shouldHaveExitValue(0)
            .shouldContain("Mismatched values for property jdk.module.addopens");
        List<String> haOpens = List.of("--add-opens=java.base/jdk.internal.loader=ALL-UNNAMED",
            "--add-opens=java.base/java.io=ALL-UNNAMED", "--add-opens=java.desktop/java.beans=ALL-UNNAMED",
            "--add-opens=java.desktop/com.sun.beans=ALL-UNNAMED", "--add-opens=java.desktop/com.sun.beans.introspect=ALL-UNNAMED",
            "--add-opens=java.desktop/com.sun.beans.util=ALL-UNNAMED");
        String haCache = Path.of("agents-opens.aot").toAbsolutePath().toString();
        List<String> record = new ArrayList<>(haOpens);
        record.addAll(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=agents-opens.aotconfig", "poc.lazy.LazyApp", "training"));
        java(record).shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        List<String> create = new ArrayList<>(haOpens);
        create.addAll(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=agents-opens.aotconfig", "-XX:AOTCache=" + haCache));
        java(create).shouldHaveExitValue(0).shouldNotContain("Mismatched values for property");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + haCache, "-XX:HotswapAgent=core",
                     "-Xlog:aot=info", "poc.lazy.LazyApp", "agentapp"))
            .shouldNotContain("Mismatched values for property")
            .shouldHaveExitValue(1)
            .shouldContain("Unable to publish AOT-linked classes for the custom system class loader: " + reason);
    }

    // The target under JDWP (suspended until the debugger resumes it); the debugger stops once at Sub.id().
    static String debug(List<String> mode) throws Exception {
        List<String> options = new ArrayList<>(baseOptions());
        options.addAll(mode);
        options.addAll(List.of("-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:0", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", "jdwp"));
        ProcessBuilder pb = ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        CompletableFuture<String> port = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (out) { out.append(line).append('\n'); }
                    if (line.startsWith("Listening for transport dt_socket at address: ")) {
                        port.complete(line.substring(line.lastIndexOf(' ') + 1).trim());
                    }
                }
            } catch (Exception e) {
                port.completeExceptionally(e);
            }
            port.complete(null);
        });
        reader.start();
        String address = port.get(120, TimeUnit.SECONDS);
        if (address == null) {
            throw new RuntimeException("no JDWP address: " + out);
        }
        AttachingConnector socket = Bootstrap.virtualMachineManager().attachingConnectors().stream()
            .filter(c -> c.name().equals("com.sun.jdi.SocketAttach")).findFirst().orElseThrow();
        Map<String, Connector.Argument> arguments = socket.defaultArguments();
        arguments.get("hostname").setValue("127.0.0.1");
        arguments.get("port").setValue(address);
        VirtualMachine vm = socket.attach(arguments);
        ClassPrepareRequest prepare = vm.eventRequestManager().createClassPrepareRequest();
        prepare.addClassFilter("poc.lazy.Sub");
        prepare.enable();
        // The debuggee is suspended by the VMStart event set (suspend=y); the loop resumes it with that set. A
        // vm.resume() here as well would be one resume too many and could undo the suspension of the ClassPrepare event.
        int breakpoints = 0;
        try {
            boolean done = false;
            while (!done) {
                EventSet events;
                try {
                    events = vm.eventQueue().remove(120_000);
                } catch (VMDisconnectedException e) {
                    break;                                    // the debuggee exited after the last event
                }
                if (events == null) {
                    throw new RuntimeException("no JDWP event: " + out);
                }
                for (Event e : events) {
                    if (e instanceof ClassPrepareEvent cp) {
                        ReferenceType sub = cp.referenceType();
                        Location at = sub.methodsByName("id").get(0).location();
                        BreakpointRequest bp = vm.eventRequestManager().createBreakpointRequest(at);
                        bp.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                        bp.enable();
                        System.out.println("DEBUGGER prepared " + sub.name() + ", breakpoint at " + at);
                    } else if (e instanceof BreakpointEvent b) {
                        breakpoints++;
                        System.out.println("DEBUGGER breakpoint " + b.location().declaringType().name() + "." + b.location().method().name()
                                           + " line " + b.location().lineNumber() + " thread " + b.thread().name()
                                           + " this " + b.thread().frame(0).thisObject().referenceType().name());
                    } else if (e instanceof VMDeathEvent || e instanceof VMDisconnectEvent) {
                        done = true;
                    }
                }
                if (!done) {
                    try {
                        events.resume();
                    } catch (VMDisconnectedException e) {
                        done = true;                          // the debuggee exited after the last event
                    }
                }
            }
        } catch (VMDisconnectedException e) {
            // The connection was lost while the debugger expected the debuggee to be suspended: report its output.
            p.waitFor(120, TimeUnit.SECONDS);
            reader.join(10_000);
            synchronized (out) { System.out.println("DEBUGGEE (" + mode.get(0) + ") lost:\n" + out); }
            throw e;
        }
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new RuntimeException("the debuggee did not finish: " + out);
        }
        reader.join();
        String text;
        synchronized (out) { text = out.toString(); }
        System.out.println("DEBUGGEE (" + mode.get(0) + ") exit " + p.exitValue() + ":\n" + text);
        if (breakpoints != 1 || p.exitValue() != 0 || !text.contains("LAZY_APP_COMPLETED jdwp")) {
            throw new RuntimeException("expected one breakpoint and a completed run, breakpoints=" + breakpoints);
        }
        return text;
    }

    static List<String> with(List<String> mode, String jvmOption, String appMode) {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of(jvmOption, "-Xlog:aot=info", "poc.lazy.LazyApp", appMode));
        return options;
    }

    static OutputAnalyzer app(List<String> mode, String jvmOption, String appMode) throws Exception {
        return java(with(mode, jvmOption, appMode)).shouldContain("LAZY_APP_COMPLETED " + appMode);
    }

    static OutputAnalyzer appArgs(List<String> mode, String jvmOption, List<String> appArgs) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of(jvmOption, "-Xlog:aot=info", "poc.lazy.LazyApp"));
        options.addAll(appArgs);
        return java(options).shouldContain("LAZY_APP_COMPLETED " + appArgs.get(0));
    }

    static List<String> baseOptions() {
        return List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-XX:+AOTAllowCustomSystemClassLoader", "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=com.intellij.util.lang.PathClassLoader",
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "-cp", classPath);
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(baseOptions());
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }
}
