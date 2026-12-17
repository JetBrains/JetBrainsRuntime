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
 * @summary A JVMTI ClassLoad callback that leaves a pending exception after the class entered the dictionary: the
 *          definition reports the exception, the defined class stays defined and usable (it is not deallocated and its
 *          loader constraints are kept), for a parallel capable loader and for one that is not.
 * @requires vm.jvmti
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm/native -agentlib:ClassLoadException -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions
 *                          -XX:+WhiteBoxAPI ClassLoadException parallel
 * @run main/othervm/native -agentlib:ClassLoadException -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions
 *                          -XX:+WhiteBoxAPI ClassLoadException serial
 */

import java.io.InputStream;
import jdk.test.whitebox.WhiteBox;

public class ClassLoadException {
    public static class Victim {
        public int value() {
            return 42;
        }
    }

    static class ParallelLoader extends ClassLoader {
        static {
            registerAsParallelCapable();
        }

        ParallelLoader() {
            super(ClassLoadException.class.getClassLoader());
        }

        Class<?> define(String name, byte[] b) {
            return defineClass(name, b, 0, b.length);
        }

        Class<?> loaded(String name) {
            return findLoadedClass(name);
        }
    }

    static class SerialLoader extends ClassLoader {
        SerialLoader() {
            super(ClassLoadException.class.getClassLoader());
        }

        Class<?> define(String name, byte[] b) {
            return defineClass(name, b, 0, b.length);
        }

        Class<?> loaded(String name) {
            return findLoadedClass(name);
        }
    }

    public static void main(String[] args) throws Exception {
        // by name only: a reference to Victim.class would load it in the application loader, whose ClassLoad event
        // the agent fails as well
        String name = "ClassLoadException$Victim";
        byte[] bytes;
        try (InputStream in = ClassLoadException.class.getResourceAsStream("ClassLoadException$Victim.class")) {
            bytes = in.readAllBytes();
        }
        boolean parallel = args[0].equals("parallel");
        ParallelLoader pl = parallel ? new ParallelLoader() : null;
        SerialLoader sl = parallel ? null : new SerialLoader();
        try {
            Class<?> c = parallel ? pl.define(name, bytes) : sl.define(name, bytes);
            throw new RuntimeException("the exception of the ClassLoad callback was not reported: " + c);
        } catch (IllegalStateException e) {
            System.out.println("DEFINE " + e);
        }
        Class<?> defined = parallel ? pl.loaded(name) : sl.loaded(name);
        if (defined == null || defined.getClassLoader() != (parallel ? pl : sl)) {
            throw new RuntimeException("the class is not defined in the test loader: " + defined);
        }
        // a class registered for deallocation would be freed by the safepoint cleanup after a GC
        WhiteBox wb = WhiteBox.getWhiteBox();
        wb.fullGC();
        wb.fullGC();
        Object o = defined.getDeclaredConstructor().newInstance();
        int value = (int) defined.getMethod("value").invoke(o);
        if (value != 42 || defined.getClassLoader() != (parallel ? pl : sl) || !defined.getName().equals(name)) {
            throw new RuntimeException("the defined class is not usable: " + value);
        }
        System.out.println("DEFINED_CLASS_USABLE " + defined + " value=" + value);
    }
}
