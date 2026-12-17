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

package poc.link;

import java.nio.file.Path;
import jdk.test.whitebox.WhiteBox;

public class LinkApp {
    public static void main(String[] args) throws Exception {
        ClassLoader scl = ClassLoader.getSystemClassLoader();
        WhiteBox wb = WhiteBox.getWhiteBox();
        // Before any use of these classes: is the constant pool resolution already in place?
        for (Class<?> c : new Class<?>[] {Registry.class, Rect.class, Square.class, AbstractShape.class}) {
            System.out.println("RESOLVED_BEFORE_USE " + c.getSimpleName()
                               + " fields=" + wb.getResolvedFieldEntriesCount(c)
                               + " methods=" + wb.getResolvedMethodEntriesCount(c));
        }

        Registry registry = new Registry();
        registry.add(new Rect(2, 3));
        registry.addAbstract(new Square(4));
        registry.add(new Circle(1));
        registry.addNumber(new Counter(7));
        Shape s = new Square(2);
        System.out.println("RESULT " + registry.summary() + " " + s + " " + new Counter(3) + " " + s.kind());
        for (Class<?> c : new Class<?>[] {Registry.class, Square.class, Circle.class, Counter.class}) {
            if (c.getClassLoader() != scl) {
                throw new AssertionError(c + " is not defined by the system loader");
            }
        }
        System.out.println("DEFINING_LOADER_OK " + scl.getClass().getName());

        System.out.println("LOADER_USER " + LoaderUser.describe());

        // A class of another loader with its own poc.link.Shape calls Registry.add(Shape).
        ChildFirstLoader child = new ChildFirstLoader(Path.of(args[0]).toUri().toURL(), scl);
        Object result = child.loadClass("poc.child.Caller").getMethod("run").invoke(null);
        System.out.println("CHILD_RESULT " + result);
        System.out.println("LINK_APP_COMPLETED");
    }
}
