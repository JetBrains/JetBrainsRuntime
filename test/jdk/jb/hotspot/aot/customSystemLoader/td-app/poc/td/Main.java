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
 */

package poc.td;

import java.io.File;
import java.lang.reflect.Executable;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Makes the builtin ArrayList.forEach hot with a SYSTEM-set Consumer, so that training records a receiver
 * profile and TrainingData that refer to Adder. Prints the MethodData installed for ArrayList.forEach
 * (WhiteBox), so the test can compare it with the archived profile. Mode "unload": then defines and drops
 * a class in a throwaway loader and runs GC, which unloads it and cleans all MethodData.
 */
public class Main {
    public static void main(String[] args) throws Exception {
        List<Integer> list = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            list.add(i);
        }
        Adder adder = new Adder();
        for (int i = 0; i < 30000; i++) {
            list.forEach(adder);
        }
        System.out.println("SUM=" + adder.sum + " ADDER_LOADER=" + Adder.class.getClassLoader().getClass().getName());

        Class<?> wbClass = Class.forName("jdk.test.whitebox.WhiteBox");
        Object wb = wbClass.getMethod("getWhiteBox").invoke(null);
        Executable forEach = ArrayList.class.getMethod("forEach", Consumer.class);
        long mdo = (long) wbClass.getMethod("getMethodData", Executable.class).invoke(wb, forEach);
        System.out.println("FOREACH_MDO=0x" + Long.toHexString(mdo));

        if (args.length > 0 && args[0].equals("unload")) {
            String entry = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(e -> e.endsWith("td-app.jar")).findFirst().orElseThrow();
            URLClassLoader tmp = new URLClassLoader(new URL[] {new File(entry).toURI().toURL()},
                                                    ClassLoader.getPlatformClassLoader());
            Object o = tmp.loadClass("poc.td.Adder").getConstructor().newInstance();
            System.out.println("TMP_CLASS " + o.getClass().getClassLoader().getClass().getName());
            o = null;
            tmp.close();
            tmp = null;
            for (int i = 0; i < 3; i++) {
                System.gc();
            }
            System.out.println("GC_DONE");
        }
        System.out.println("APP_COMPLETED");
    }
}
