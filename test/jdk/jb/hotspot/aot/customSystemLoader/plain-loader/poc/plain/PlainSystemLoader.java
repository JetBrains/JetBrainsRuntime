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

package poc.plain;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;

/**
 * A java.system.class.loader without the binding method: parent-first to the platform loader, search
 * order from java.class.path. The JDK finds no protocol method and does not bind it.
 */
public class PlainSystemLoader extends URLClassLoader {
    public PlainSystemLoader(ClassLoader builtinAppLoader) {
        super(urls(), ClassLoader.getPlatformClassLoader());
    }

    private static URL[] urls() {
        String[] entries = System.getProperty("java.class.path").split(File.pathSeparator);
        URL[] urls = new URL[entries.length];
        for (int i = 0; i < entries.length; i++) {
            try {
                urls[i] = new File(entries[i]).toURI().toURL();
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException(e);
            }
        }
        return urls;
    }

    public static void main(String[] args) throws Exception {
        ClassLoader scl = ClassLoader.getSystemClassLoader();
        System.out.println("SYSTEM_LOADER=" + scl.getClass().getName());
        Class<?> dependent = Class.forName("poc.app.Dependent", true, scl);
        Object result = dependent.getMethod("compute").invoke(dependent.getConstructor().newInstance());
        System.out.println("RESULT=" + result + " loader=" + dependent.getClassLoader().getClass().getName());
        System.out.println("APP_COMPLETED");
    }
}
