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

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;

import jdk.test.whitebox.WhiteBox;

public class CustomSystemLoaderFallbackApp {
    public static void main(String[] args) throws Exception {
        boolean customSystem = args.length == 2 && args[1].equals("custom");
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        String expectedName = customSystem
            ? System.getProperty("java.system.class.loader")
            : "jdk.internal.loader.ClassLoaders$AppClassLoader";
        if (!systemLoader.getClass().getName().equals(expectedName)) {
            throw new RuntimeException("Unexpected system loader: " + systemLoader);
        }
        if (CustomSystemLoaderFallbackApp.class.getClassLoader() != systemLoader) {
            throw new RuntimeException("Application must be defined by the system loader");
        }
        if (Thread.currentThread().getContextClassLoader() != systemLoader) {
            throw new RuntimeException("Unexpected thread context class loader");
        }

        System.out.println("APP_LOADER=" + (customSystem ? "custom" : "builtin"));
        WhiteBox wb = WhiteBox.getWhiteBox();
        if (Boolean.getBoolean("test.inject.builtin.application.copy")) {
            if (!customSystem) {
                throw new RuntimeException("Duplicate injection requires a custom system loader");
            }
            ClassLoader builtin = systemLoader.getClass().getClassLoader();
            Class<?> duplicate = Class.forName(CustomSystemLoaderFallbackApp.class.getName(), false, builtin);
            if (duplicate == CustomSystemLoaderFallbackApp.class || duplicate.getClassLoader() != builtin) {
                throw new RuntimeException("Builtin application copy was not created");
            }
            System.out.println("BUILTIN_APPLICATION_COPY_INJECTED");
        }
        checkSingleDefinition(wb, CustomSystemLoaderFallbackApp.class);
        System.out.println("COMPACT_HEADERS=" + wb.getBooleanVMFlag("UseCompactObjectHeaders"));
        System.out.println("SHARING=" + wb.isSharingEnabled());
        System.out.println("APP_SHARED=" + wb.isSharedClass(CustomSystemLoaderFallbackApp.class));

        // The custom JAR is deliberately absent from the application classpath.
        try (CustomLoader loader = new CustomLoader(new File(args[0]).toURI().toURL())) {
            Class<?> target = loader.loadClass("SimpleCusty");
            if (target.getClassLoader() != loader) {
                throw new RuntimeException("Custom class must retain its defining loader");
            }
            Object instance = target.getDeclaredConstructor().newInstance();
            if (!instance.toString().equals("Instance of SimpleCusty")) {
                throw new RuntimeException("Unexpected custom class instance: " + instance);
            }
            System.out.println("CUSTOM_CLASS_OK");
        }
        checkSingleDefinition(wb, CustomLoader.class);
        checkSingleDefinition(wb, CustomSystemLoaderFallbackApp.class);
        System.out.println("MAIN_COMPLETED");
    }

    private static void checkSingleDefinition(WhiteBox wb, Class<?> klass) {
        int count = wb.countAliveClasses(klass.getName());
        if (count != 1) {
            throw new RuntimeException("Duplicate class definitions: " + klass.getName() + ", count=" + count);
        }
        System.out.println("CLASS_DEFINITIONS[" + klass.getName() + "]=" + count);
    }

    // Model the important property of PathClassLoader: the custom system loader
    // defines application classes itself instead of delegating them to AppClassLoader.
    public static class SystemLoader extends URLClassLoader {
        public SystemLoader(ClassLoader parent) throws Exception {
            super(classpathURLs(), parent.getParent());
        }

        private void appendToClassPathForInstrumentation(String path) throws Exception {
            addURL(new File(path).toURI().toURL());
            System.out.println("APPEND_CUSTOM_SYSTEM_LOADER=" + path);
        }

        private static URL[] classpathURLs() throws Exception {
            String[] entries = System.getProperty("java.class.path").split(File.pathSeparator);
            URL[] urls = new URL[entries.length];
            for (int i = 0; i < entries.length; i++) {
                urls[i] = new File(entries[i]).toURI().toURL();
            }
            return urls;
        }
    }

    public static class AlternateSystemLoader extends SystemLoader {
        public AlternateSystemLoader(ClassLoader parent) throws Exception {
            super(parent);
        }
    }

    public static class CustomLoader extends URLClassLoader {
        public CustomLoader(URL url) {
            super(new URL[] {url}, ClassLoader.getPlatformClassLoader());
        }
    }
}
