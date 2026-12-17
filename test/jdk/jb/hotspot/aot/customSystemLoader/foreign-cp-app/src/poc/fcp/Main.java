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

package poc.fcp;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;

// Loaded by the system PathClassLoader; runs poc.foreign.Holder in a URLClassLoader of its own (another custom loader).
public class Main {
    public static void main(String[] args) throws Exception {
        URL jar = Path.of(args[0]).toUri().toURL();
        try (URLClassLoader foreign = new URLClassLoader(new URL[] {jar}, Main.class.getClassLoader())) {
            Class<?> c = Class.forName("poc.foreign.Holder", true, foreign);
            Object result = c.getMethod("run").invoke(c.getDeclaredConstructor().newInstance());
            System.out.println("FOREIGN " + result + " loader=" + c.getClassLoader().getClass().getName());
        }
        System.out.println("FCP_COMPLETED " + new Shared().id());
    }
}
