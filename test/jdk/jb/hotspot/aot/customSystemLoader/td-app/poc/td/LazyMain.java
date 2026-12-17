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

package poc.td;

import java.io.File;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Lazy installation: the builtin ArrayList.forEach has an archived profile whose receiver row points to the
 * archived Adder. C2 compiles forEach before Adder is requested (the row points to a class that is not
 * installed), then Adder is requested and used, forEach is compiled again, and a GC with a class unloading
 * cleans all MethodData.
 */
public class LazyMain {
    public static void main(String[] args) throws Exception {
        Class<?> wbClass = Class.forName("jdk.test.whitebox.WhiteBox");
        Object wb = wbClass.getMethod("getWhiteBox").invoke(null);
        Method alive = wbClass.getMethod("countAliveClasses", String.class);
        Method enqueue = wbClass.getMethod("enqueueMethodForCompilation", Executable.class, int.class);
        Method compiled = wbClass.getMethod("isMethodCompiled", Executable.class);
        Method deoptimize = wbClass.getMethod("deoptimizeMethod", Executable.class);
        Method mdo = wbClass.getMethod("getMethodData", Executable.class);
        Executable forEach = ArrayList.class.getMethod("forEach", Consumer.class);

        Method state = wbClass.getMethod("aotCustomLoaderClassState", String.class);
        int aliveBefore = (int) alive.invoke(wb, "poc.td.Adder");
        int stateBefore = (int) state.invoke(wb, "poc.td.Adder");
        boolean queued = (boolean) enqueue.invoke(wb, forEach, 4);
        System.out.println("LAZY_TD_BEFORE adderAlive=" + aliveBefore + " queued=" + queued
                           + " compiled=" + compiled.invoke(wb, forEach)
                           + " FOREACH_MDO=0x" + Long.toHexString((long) mdo.invoke(wb, forEach))
                           + " adderAliveAfterCompile=" + alive.invoke(wb, "poc.td.Adder")
                           + " stateBefore=0x" + Integer.toHexString(stateBefore)
                           + " stateAfterCompile=0x" + Integer.toHexString((int) state.invoke(wb, "poc.td.Adder")));

        List<Integer> list = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            list.add(i);
        }
        Adder adder = new Adder(); // installs Adder now
        for (int i = 0; i < 30000; i++) {
            list.forEach(adder);
        }
        System.out.println("SUM=" + adder.sum + " adderAlive=" + alive.invoke(wb, "poc.td.Adder")
                           + " stateAfterUse=0x" + Integer.toHexString((int) state.invoke(wb, "poc.td.Adder")));
        deoptimize.invoke(wb, forEach);
        boolean requeued = (boolean) enqueue.invoke(wb, forEach, 4);
        System.out.println("LAZY_TD_AFTER queued=" + requeued + " compiled=" + compiled.invoke(wb, forEach)
                           + " mdo=0x" + Long.toHexString((long) mdo.invoke(wb, forEach)));

        String entry = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
            .filter(e -> e.endsWith("td-app.jar")).findFirst().orElseThrow();
        URLClassLoader tmp = new URLClassLoader(new URL[] {new File(entry).toURI().toURL()}, ClassLoader.getPlatformClassLoader());
        Object o = tmp.loadClass("poc.td.Adder").getConstructor().newInstance();
        System.out.println("TMP_CLASS " + o.getClass().getClassLoader().getClass().getName());
        o = null;
        tmp.close();
        tmp = null;
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        for (int i = 0; i < 3000; i++) {
            list.forEach(adder);
        }
        System.out.println("GC_DONE SUM=" + adder.sum);
        System.out.println("APP_COMPLETED");
    }
}
