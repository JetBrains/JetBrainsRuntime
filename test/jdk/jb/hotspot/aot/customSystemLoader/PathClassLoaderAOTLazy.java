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
 * @summary Install SYSTEM classes on demand and check concurrent requests, failures, and class unloading.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=900 PathClassLoaderAOTLazy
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
public class PathClassLoaderAOTLazy {
    // A fatal failure of a lazy install (after the initialization of the VM)
    static final String RUN_TIME_EXIT = "Error occurred while loading an AOT-linked class after the initialization of the VM";
    static final String PAUSE = "-Djdk.test.aot.restorePause=poc.lazy.Base:";
    static final String SHARED_PAUSE = "-Djdk.test.aot.restorePause=poc.lazy.Shared:";
    static String classPath;
    static String childJar;
    static String cache;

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
        if (!CompilerUtils.compile(src.resolve("child"), Path.of("child-classes"), "-cp", appClasses.toString())) {
            throw new RuntimeException("Compilation of the child classes failed");
        }
        childJar = Path.of("lazy-child.jar").toAbsolutePath().toString();
        JarUtils.createJarFile(Path.of(childJar), Path.of("child-classes"));
        classPath = pclJar + File.pathSeparator + appJar;
        cache = Path.of("lazy.aot").toAbsolutePath().toString();

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=lazy.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=lazy.aotconfig", "-XX:AOTCache=" + cache, "-Xlog:aot+link=info"))
            .shouldHaveExitValue(0).shouldContain("wrote 10 class(es) for category custom");

        System.out.println("CASE: on request, with the supertypes; an unrequested class stays uninstalled");
        lazy("basic", List.of())
            .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
            .shouldContain("BASIC id=sub:base shared=true/true loaderOk=true")
            .shouldContain("ALIVE Base=1 Sub=1 Leaf=0")
            // install lines (aot+load), not the linking lines (aot+link)
            .shouldMatch("\\[aot,load\\] custom poc\\.lazy\\.Base$").shouldMatch("\\[aot,load\\] custom poc\\.lazy\\.Sub$")
            .shouldNotMatch("\\[aot,load\\] custom poc\\.lazy\\.Leaf$")
            .shouldMatch("custom poc.lazy.Sub linked: verification constraints checked now \\([0-9]+\\), bytecodes verified during assembly");

        System.out.println("CASE: concurrent first requests of one class");
        lazy("same", List.of(PAUSE + "after-claim"))
            .shouldContain("Install of poc.lazy.Base paused after the claim")
            .shouldContain("SAME same=true shared=true alive=1");

        System.out.println("CASE: subclass and supertype requested while the supertype's install is paused");
        lazy("subsuper", List.of(PAUSE + "after-claim"))
            .shouldContain("SUBSUPER sameSub=true superOk=true shared=true/true alive=1/1");

        System.out.println("CASE: definition from bytes while the install is paused");
        lazy("bytes", List.of(PAUSE + "after-claim"))
            .shouldMatch("BYTES define=java.lang.LinkageError: .*attempted duplicate class definition for poc.lazy.Base.* "
                         + "shared=true forName=true alive=1");

        System.out.println("CASE: use between the dictionary insert and READY");
        lazy("insert", List.of(PAUSE + "after-insert"))
            .shouldContain("Install of poc.lazy.Base paused after the dictionary insert")
            .shouldContain("INSERT used=base whilePaused=true same=true subOk=true shared=true");

        System.out.println("CASE: real loadClass/forName requests, overlapping hierarchies, paused install of Base");
        lazy("loadclass", List.of(PAUSE + "after-claim"))
            .shouldContain("LOADCLASS mid=true chain=true iface=true ifaceWhilePaused=true shared=truetruetrue alive=111 tag=iface");
        System.out.println("CASE: the paused thread holds the class-loading lock of Base");
        lazy("loadclass2", List.of(PAUSE + "after-claim"))
            .shouldMatch("LOADCLASS2 base=true superOk=true define=java.lang.LinkageError: .*attempted duplicate class definition "
                         + "for poc.lazy.Sub.* alive=11");

        System.out.println("CASE: failure after claim withdraws Base and unblocks both requesters");
        lazy("injectwait", List.of(PAUSE + "after-claim", "-Djdk.test.aot.injectInstallFailureAtClaim=3",
                                  "-Djdk.test.aot.injectInstallFailureMessage=none"))
            .shouldContain("Install of poc.lazy.Base paused after the claim")
            .shouldContain("CLAIM_FAILURE java.lang.StackOverflowError")
            .shouldContain("CLAIM_RETRY class class poc.lazy.Base")
            .shouldContain("CLAIM_SUB class class poc.lazy.Sub")
            .shouldContain("Withdrawn AOT-linked class poc.lazy.Base");
        System.out.println("CASE: requests (findLoadedClass, the VM install) near the end of the stack: a StackOverflowError "
                           + "goes to the requester and the install continues one frame higher; the only allowed outcome "
                           + "is the installed class (no VM crash, no VM exit, no other error)");
        lazy("deepstack", List.of())
            .shouldMatch("DEEP_REQUEST class class poc.lazy.Leaf soes=(some|none)")
            .shouldNotContain("Unexpected exception when loading aot-linked classes.")
            .shouldNotContain("Exception in thread");
        System.out.println("CASE: Class.forName near the end of the stack, then retry after unwinding");
        for (int pad = 0; pad < 6; pad++) {
            java(List.of("-XX:AOTMode=off", "poc.lazy.LazyApp", "deepforname", Integer.toString(pad)))
                .shouldHaveExitValue(0).shouldContain("DEEP_FORNAME class class poc.lazy.Leaf");
            lazy("deepforname-retry", List.of(Integer.toString(pad)))
                .shouldContain("DEEP_FORNAME class class poc.lazy.Leaf")
                .shouldNotContain("Recursive update");
        }
        System.out.println("CASE: failure after a lazy install (class in the dictionary): fatal");
        // installs: 1 LazyApp, 2 ChildFirst (by LazyApp's link), 3 Base
        java(lazyOptions("basic", List.of("-Djdk.test.aot.injectPublicationFailureAfter=3")))
            .shouldHaveExitValue(1)
            .shouldMatch("Injected publication failure after 3 AOT-linked class\\(es\\) of the custom system class loader: "
                         + "poc.lazy.Base is in the loader's dictionary, state PUBLISHED")
            .shouldContain("Unexpected exception when loading aot-linked classes.")
            .shouldContain(RUN_TIME_EXIT).shouldNotContain("Error occurred during initialization of VM")
            .shouldNotContain("BASIC").shouldNotContain("LAZY_APP_COMPLETED");

        System.out.println("CASE: late loader constraint, ordinary loading (control)");
        OutputAnalyzer ordinary = java(List.of("-XX:AOTMode=off", "poc.lazy.LazyApp", "constraint", childJar))
            .shouldHaveExitValue(0).shouldContain("CALLER api");
        String expected = "java.lang.LinkageError: loader constraint violation: loader com.intellij.util.lang.PathClassLoader";
        ordinary.shouldContain("REQUEST1 " + expected).shouldContain("REQUEST2 " + expected)
                .shouldContain("LAZY_APP_COMPLETED constraint");
        System.out.println("CASE: late loader constraint, lazy: the same error from the define, the process continues");
        lazy("constraint", List.of(childJar))
            .shouldContain("CALLER api")
            .shouldContain("REQUEST1 " + expected).shouldContain("REQUEST2 " + expected)
            .shouldContain("Withdrawn AOT-linked class poc.lazy.Shared")
            .shouldContain("LAZY_APP_COMPLETED constraint");
        constraintOrders(expected);
    }

    // Loader constraint added by another loader, three orders. Ordinary loading reports the conflict to the
    // requester or to the caller and continues in both orders.
    static void constraintOrders(String expected) throws Exception {
        System.out.println("CASE: class loaded before the constraint, ordinary loading (control)");
        java(List.of("-XX:AOTMode=off", "poc.lazy.LazyApp", "loadfirst", childJar))
            .shouldHaveExitValue(0).shouldContain("SHARED class class poc.lazy.Shared")
            .shouldMatch("CALLER java.lang.LinkageError: loader constraint violation: when resolving method .*Api.take")
            .shouldContain("LAZY_APP_COMPLETED loadfirst");
        System.out.println("CASE: class loaded before the constraint, lazy: the same");
        lazy("loadfirst", List.of(childJar))
            .shouldContain("SHARED class class poc.lazy.Shared")
            .shouldMatch("CALLER java.lang.LinkageError: loader constraint violation: when resolving method .*Api.take");

        // A constraint for (Shared, system loader) with the child's own Shared, added while the install of Shared is
        // paused, by the state of the entry before the request (none, or without a class) and by the side of the
        // system loader in the added constraint (loader2: the child's Caller calls Api.take; loader1: a system loader
        // lookup resolves ChildApi.take of the child loader). Before the define's constraint check (after-claim,
        // before-define) the constraint wins, as "constraint first" with ordinary loading; after the dictionary
        // insert it loses, as "class first".
        String defineFailure = "loader constraint violation: loader com.intellij.util.lang.PathClassLoader";
        for (String entry : List.of("none", "empty")) {
            for (String side : List.of("callee", "caller")) {
                String before = entry.equals("none") ? "0" : "1";
                String added = side.equals("callee") ? "value api" : "value childapi";
                for (String pause : List.of("after-claim", "before-define")) {
                    System.out.println("CASE: race " + entry + "/" + side + ", paused " + pause + ": the constraint wins, "
                                       + "the request gets the LinkageError, the class is withdrawn");
                    lazy("race", List.of(SHARED_PAUSE + pause, "-Xlog:class+loader+constraints=info", childJar, entry, side))
                        .shouldContain("STATE_BEFORE_REQUEST constraint=" + before)
                        .shouldContain("STATE_AT_PAUSE constraint=" + before + " class=0x100")   // claimed, allocated
                        .shouldContain("CONFLICT " + added)
                        .shouldContain("STATE_AFTER_CONFLICT constraint=2")
                        .shouldContain("SHARED java.lang.LinkageError: " + defineFailure)
                        .shouldContain("STATE_AFTER_REQUEST class=0x400")                       // WITHDRAWN, not loaded
                        .shouldContain("REQUEST1 java.lang.LinkageError: " + defineFailure)
                        .shouldContain("REQUEST2 java.lang.LinkageError: " + defineFailure)
                        .shouldContain("CONFLICT_AGAIN " + added)
                        .shouldNotContain("SHARED class").shouldNotContain("REQUEST1 class");
                }
                System.out.println("CASE: race " + entry + "/" + side + ", paused after-insert: the constraint loses");
                OutputAnalyzer inserted = lazy("race", List.of(SHARED_PAUSE + "after-insert", "-Xlog:class+loader+constraints=info",
                                                               childJar, entry, side))
                    .shouldContain("Install of poc.lazy.Shared paused after the dictionary insert")
                    .shouldContain("STATE_BEFORE_REQUEST constraint=" + before)
                    // an entry without a class: the define's check_or_update recorded the class in it
                    .shouldContain("STATE_AT_PAUSE constraint=" + (entry.equals("none") ? "0" : "2"))
                    .shouldContain("SHARED class class poc.lazy.Shared")
                    .shouldContain("STATE_AFTER_REQUEST class=0x201")                       // READY, loaded
                    .shouldContain("REQUEST1 class class poc.lazy.Shared")
                    .shouldContain("REQUEST2 class class poc.lazy.Shared");
                if (entry.equals("empty")) {
                    // the child's own definition of its Shared fails: the entry holds the system loader's class
                    inserted.shouldContain("CONFLICT java.lang.LinkageError: loader constraint violation: loader poc.lazy.ChildFirst");
                } else if (side.equals("callee")) {
                    inserted.shouldMatch("CONFLICT java.lang.LinkageError: loader constraint violation: when resolving method .*Api.take");
                } else {
                    inserted.shouldMatch("CONFLICT java.lang.IllegalAccessException: .*ChildApi.take.* \\[cause java.lang.LinkageError: "
                                         + "loader constraint violation: when resolving method .*ChildApi.take");
                }
            }
        }
        System.out.println("CASE: constraint before the define with two waiting requesters: each attempt fails at the define");
        lazy("bindfailwaiters", List.of(SHARED_PAUSE + "after-claim", childJar))
            .shouldContain("CONFLICT value api")
            .shouldContain("SHARED java.lang.LinkageError: " + defineFailure)
            .shouldContain("WAITER1 java.lang.LinkageError: " + defineFailure)
            .shouldContain("WAITER2 class null")
            .shouldContain("STATE_AFTER class=0x400 waiters=0")
            .shouldContain("REQUEST1 java.lang.LinkageError: " + defineFailure);
        System.out.println("CASE: class unloading GC while Shared is restored and not defined");
        List<String> gc = new ArrayList<>(List.of(SHARED_PAUSE + "before-define", "-Xlog:class+unload=info"));
        if (Platform.isDebugBuild()) {
            gc.addAll(List.of("-XX:+VerifyBeforeGC", "-XX:+VerifyAfterGC"));
        }
        gc.add(childJar);
        lazy("gcbind", gc)
            .shouldContain("STATE_AT_PAUSE constraint=0")
            .shouldContain("THROWAWAY value api")
            .shouldContain("STATE_BEFORE_GC constraint=1")        // the throwaway loader's constraint, no class yet
            .shouldContain("STATE_AFTER_GC constraint=0 caller2alive=0")
            .shouldContain("unloading class poc.lazy.Caller2")
            .shouldContain("SHARED class class poc.lazy.Shared")
            .shouldContain("STATE_AFTER class=0x201")
            .shouldMatch("CALLER java.lang.LinkageError: loader constraint violation: when resolving method .*Api.take");
    }

    static OutputAnalyzer lazy(String mode, List<String> extra) throws Exception {
        return java(lazyOptions(mode, extra)).shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED " + mode)
                                             .shouldNotContain("DEADLOCK_SUSPECTED");
    }

    static List<String> lazyOptions(String mode, List<String> extra) {
        List<String> options = new ArrayList<>();
        List<String> appArgs = new ArrayList<>();
        for (String e : extra) {
            (e.startsWith("-") ? options : appArgs).add(e);
        }
        options.addAll(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache,
                               "-Xlog:aot=info,aot+load=info,aot+link=debug", "poc.lazy.LazyApp", mode));
        options.addAll(appArgs);
        return options;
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
