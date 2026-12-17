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

package poc.pkg.a;

import com.intellij.util.lang.UrlClassLoader;

// Prints the Package of classes in one package (Main, A1, A2), another package (B1), the unnamed
// package (Top) and, in the "late" mode, of a class defined later by the ordinary path in an existing
// package (Late). Lines starting with "PKG " must be the same with and without the AOT cache.
public class Main {
    public static void main(String[] args) throws Exception {
        ClassLoader scl = ClassLoader.getSystemClassLoader();
        System.out.println("SYSTEM_LOADER=" + scl.getClass().getName());
        UrlClassLoader pcl = (UrlClassLoader) scl;
        System.out.println("PRELOADED_BEFORE_USE A1=" + pcl.hasLoadedClass("poc.pkg.a.A1")
                           + " B1=" + pcl.hasLoadedClass("poc.pkg.b.B1") + " Top=" + pcl.hasLoadedClass("Top"));
        // Before any Class.getPackage() call, which would define a missing Package lazily. Publication
        // defines the packages of all published classes up front; the ordinary path when a class loads.
        System.out.println("EARLY_PKG defined a=" + (scl.getDefinedPackage("poc.pkg.a") != null)
                           + " b=" + (scl.getDefinedPackage("poc.pkg.b") != null)
                           + " unnamed=" + (scl.getDefinedPackage("") != null));
        Class<?> top = Class.forName("Top", true, scl);
        int sum = A2.value() + poc.pkg.b.B1.value() + (int) top.getMethod("value").invoke(null);
        System.out.println("RESULT=" + sum);
        Package a = Main.class.getPackage();
        report(Main.class, a);
        report(A1.class, a);
        report(A2.class, a);
        report(poc.pkg.b.B1.class, a);
        report(top, a);
        if (args.length > 0 && args[0].equals("late")) {
            report(Class.forName("poc.pkg.a.Late", true, scl), a);
        }
        System.out.println("PKG defined_names=" + java.util.Arrays.stream(scl.getDefinedPackages())
                           .map(Package::getName).filter(n -> n.isEmpty() || n.startsWith("poc.")).sorted().toList());
        System.out.println("APP_COMPLETED");
    }

    static void report(Class<?> c, Package a) {
        Package p = c.getPackage();
        System.out.println("PKG " + c.getName() + " name=" + p.getName()
            + " spec=" + p.getSpecificationTitle() + "/" + p.getSpecificationVersion() + "/" + p.getSpecificationVendor()
            + " impl=" + p.getImplementationTitle() + "/" + p.getImplementationVersion() + "/" + p.getImplementationVendor()
            + " sealed=" + p.isSealed() + " sameAsMain=" + (p == a)
            + " sameAsDefined=" + (p == c.getClassLoader().getDefinedPackage(p.getName()))
            + " loaderOk=" + (c.getClassLoader() == ClassLoader.getSystemClassLoader()));
    }
}
