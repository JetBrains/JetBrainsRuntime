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

package poc.pin;

import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.net.URL;
import java.net.URLClassLoader;
import com.intellij.util.lang.UrlClassLoader;
import jdk.test.whitebox.WhiteBox;

// Definitions of set names from bytes, past the loader's findLoadedClass: UrlClassLoader.consumeClassData
// (as ServiceProxyGenerator does) and Lookup.defineClass. Also delegation from a child loader.
public class PinApp {
    public static void main(String[] args) throws Throwable {
        ClassLoader scl = ClassLoader.getSystemClassLoader();
        if (args.length > 0 && args[0].equals("training")) {
            Class.forName("poc.pin.Unused", false, scl);
            Class.forName("poc.pin.Unused2", false, scl);
            System.out.println("PIN_APP_COMPLETED");
            return;
        }
        WhiteBox wb = WhiteBox.getWhiteBox();
        // Installed first (lazy SYSTEM set: on request), then defined from bytes past findLoadedClass.
        for (String name : new String[] {"poc.pin.Unused", "poc.pin.Unused2"}) {
            System.out.println("INSTALLED " + name + " shared=" + wb.isSharedClass(Class.forName(name, false, scl)));
        }
        try {
            Class<?> c = ((UrlClassLoader) scl).consumeClassData("poc.pin.Unused", bytes("poc/pin/Unused.class"));
            System.out.println("CONSUME_CLASS_DATA defined shared=" + wb.isSharedClass(c));
        } catch (LinkageError e) {
            System.out.println("CONSUME_CLASS_DATA " + e.getClass().getName() + ": " + e.getMessage());
        }
        try {
            Class<?> c = MethodHandles.lookup().defineClass(bytes("poc/pin/Unused2.class"));
            System.out.println("LOOKUP_DEFINE_CLASS defined shared=" + wb.isSharedClass(c));
        } catch (LinkageError e) {
            System.out.println("LOOKUP_DEFINE_CLASS " + e.getClass().getName() + ": " + e.getMessage());
        }
        // A rejected duplicate stays in the loader's class list until the next safepoint cleans the
        // deallocate list; after that only defined classes are counted.
        wb.fullGC();
        for (String name : new String[] {"poc.pin.Unused", "poc.pin.Unused2"}) {
            Class<?> c = Class.forName(name, true, scl);
            Class<?> fromChild = new URLClassLoader(new URL[0], scl).loadClass(name);
            System.out.println("CLASS " + name + " shared=" + wb.isSharedClass(c) + " alive=" + wb.countAliveClasses(name)
                               + " sameFromChild=" + (fromChild == c) + " loaderOk=" + (c.getClassLoader() == scl)
                               + " id=" + c.getMethod("id").invoke(null));
        }
        System.out.println("PIN_APP_COMPLETED");
    }

    static byte[] bytes(String resource) throws Exception {
        try (InputStream in = PinApp.class.getClassLoader().getResourceAsStream(resource)) {
            return in.readAllBytes();
        }
    }
}
