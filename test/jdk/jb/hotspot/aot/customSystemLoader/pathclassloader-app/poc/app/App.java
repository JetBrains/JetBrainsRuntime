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

package poc.app;

import com.intellij.util.lang.PathClassLoader;
import com.intellij.util.lang.UrlClassLoader;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.constant.ConstantDescs;
import java.nio.file.Path;
import java.security.AllPermission;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;

public class App {
    public static void main(String[] args) throws Exception {
        ClassLoader scl = ClassLoader.getSystemClassLoader();
        System.out.println("SYSTEM_LOADER=" + scl.getClass().getName());
        UrlClassLoader pcl = (UrlClassLoader) scl;
        System.out.println("PACKAGE_DEFINED=" + (scl.getDefinedPackage("poc.app") != null));
        System.out.println("PRELOADED_BEFORE_USE Leaf=" + pcl.hasLoadedClass("poc.app.Leaf")
                           + " Dependent=" + pcl.hasLoadedClass("poc.app.Dependent"));
        String mode = args.length > 0 ? args[0] : "";
        if (mode.equals("transform")) {
            ((PathClassLoader) scl).setTransformer((loader, name, bytes) -> {
                if (!name.equals("poc.app.Leaf")) return null;
                ClassFile cf = ClassFile.of();
                return cf.transformClass(cf.parse(bytes),
                    ClassTransform.endHandler(b -> b.withField("injected", ConstantDescs.CD_int, 0)));
            });
        }
        int result = new Dependent().compute();
        System.out.println("RESULT=" + result);
        check(Leaf.class.getClassLoader() == scl, "Leaf defined by the system PathClassLoader");
        check(Dependent.class.getClassLoader() == scl, "Dependent defined by the system PathClassLoader");
        System.out.println("DEFINING_LOADER_OK " + Leaf.class.getClassLoader() + " " + Dependent.class.getClassLoader());
        if (mode.equals("transform")) {
            boolean injected = false;
            try { Leaf.class.getDeclaredField("injected"); injected = true; } catch (NoSuchFieldException e) { }
            System.out.println("LEAF_TRANSFORMED=" + injected);
        }
        if (mode.equals("probe")) {
            // Not referenced symbolically, so training never loads it.
            Class<?> ordinary = Class.forName("poc.app.LateProbe", false, scl);
            check(ordinary.getClassLoader() == scl, "LateProbe defined by the system PathClassLoader");
            ProtectionDomain reference = ordinary.getProtectionDomain();
            for (Class<?> c : new Class<?>[] {Leaf.class, Dependent.class, ordinary}) {
                ProtectionDomain pd = c.getProtectionDomain();
                CodeSource cs = pd.getCodeSource();
                System.out.println("PD " + c.getName()
                    + " sameAsOrdinary=" + (pd == reference)
                    + " loaderBound=" + (pd.getClassLoader() == scl)
                    + " codeSource=" + (cs == null ? "none" : "location:" + cs.getLocation()
                                        + ",certificates:" + (cs.getCertificates() == null ? "null" : "present"))
                    + " permissions=" + (pd.getPermissions() == null ? "null" : "present")
                    + " allPermission=" + pd.implies(new AllPermission()));
            }
        }
        if (mode.equals("sibling")) {
            String jar = args[1];
            PathClassLoader sibling = new PathClassLoader(UrlClassLoader.build()
                .files(List.of(Path.of(jar))).parent(ClassLoader.getPlatformClassLoader()));
            Class<?> leaf = sibling.loadClass("poc.app.Leaf");
            Class<?> dep = sibling.loadClass("poc.app.Dependent");
            check(leaf.getClassLoader() == sibling && dep.getClassLoader() == sibling, "sibling defines its own classes");
            check(leaf != Leaf.class && dep != Dependent.class, "sibling classes are distinct");
            Object d = dep.getConstructor().newInstance();
            Object r = dep.getMethod("compute").invoke(d);
            System.out.println("SIBLING_OK result=" + r + " loader=" + sibling);
        }
        if (mode.equals("mutate")) {
            PathClassLoader loader = (PathClassLoader) scl;
            List<Path> before = loader.getFiles();
            List<Path> reversed = new java.util.ArrayList<>(before);
            java.util.Collections.reverse(reversed);
            try {
                loader.reset(reversed);
                System.out.println("RESET_ALLOWED");
            } catch (IllegalStateException e) {
                System.out.println("RESET_REFUSED unchanged=" + loader.getFiles().equals(before));
            }
            loader.addFiles(List.of(Path.of(args[1])));
            System.out.println("APPEND_ALLOWED");
            try {
                loader.setTransformer((l, name, bytes) -> null);
                System.out.println("SET_TRANSFORMER_ALLOWED");
            } catch (IllegalStateException e) {
                System.out.println("SET_TRANSFORMER_REFUSED");
            }
        }
        if (mode.equals("reregister")) {
            // Repeated calls of the binding method (here: by application code after the JDK's call) must
            // not change the loader, whatever guard they pass.
            PathClassLoader loader = (PathClassLoader) scl;
            List<Path> before = loader.getFiles();
            java.util.function.BiPredicate<Integer, String[]> permissive = (k, o) -> true;
            System.out.println("REBIND_FOREIGN=" + rebind(loader, permissive));
            java.lang.reflect.Field f = PathClassLoader.class.getDeclaredField("aotGuard");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.function.BiPredicate<Integer, String[]> jdkGuard =
                (java.util.function.BiPredicate<Integer, String[]>) f.get(loader);
            if (jdkGuard == null) {
                System.out.println("REBIND_JDK_GUARD none");
            } else {
                java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();
                java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
                List<Thread> threads = new java.util.ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    Thread t = new Thread(() -> {
                        try {
                            go.await();
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (rebind(loader, jdkGuard).equals("accepted")) {
                            accepted.incrementAndGet();
                        }
                    });
                    t.start();
                    threads.add(t);
                }
                go.countDown();
                for (Thread t : threads) {
                    t.join();
                }
                System.out.println("REBIND_JDK_GUARD_CONCURRENT_ACCEPTED=" + accepted.get()
                                   + " guard_unchanged=" + (f.get(loader) == jdkGuard));
            }
            List<Path> reversed = new java.util.ArrayList<>(before);
            java.util.Collections.reverse(reversed);
            try {
                loader.reset(reversed);
                System.out.println("RESET_ALLOWED");
            } catch (IllegalStateException e) {
                System.out.println("RESET_REFUSED unchanged=" + loader.getFiles().equals(before));
            }
            try {
                loader.setTransformer((l, name, bytes) -> null);
                System.out.println("SET_TRANSFORMER_ALLOWED");
            } catch (IllegalStateException e) {
                System.out.println("SET_TRANSFORMER_REFUSED");
            }
        }
        if (mode.equals("bypass")) {
            PathClassLoader loader = (PathClassLoader) scl;
            List<Path> before = new java.util.ArrayList<>(loader.getFiles());
            List<Path> reversed = new java.util.ArrayList<>(before);
            java.util.Collections.reverse(reversed);
            // Created first, so that its class is loaded before the search order can change.
            // 3. A collection that yields the allowed order on the first traversal and another order later.
            java.util.Collection<Path> flip = new java.util.AbstractCollection<>() {
                int traversals;
                @Override public java.util.Iterator<Path> iterator() {
                    return (traversals++ == 0 ? before : reversed).iterator();
                }
                @Override public int size() {
                    return before.size();
                }
            };
            // 1. The ClassPath object is public: change it without going through PathClassLoader.reset().
            try {
                loader.getClassPath().reset(reversed);
                System.out.println("DIRECT_RESET_ALLOWED");
            } catch (IllegalStateException e) {
                System.out.println("DIRECT_RESET_REFUSED unchanged=" + loader.getFiles().equals(before));
            }
            // 2. The list returned by getFiles() must not write through to the search order.
            try {
                loader.getFiles().set(0, loader.getFiles().get(loader.getFiles().size() - 1));
                System.out.println("FILES_VIEW_WRITABLE unchanged=" + loader.getFiles().equals(before));
            } catch (UnsupportedOperationException e) {
                System.out.println("FILES_VIEW_READONLY");
            }
            try {
                loader.reset(flip);
                System.out.println("FLIP_APPLIED=" + (loader.getFiles().equals(before) ? "checked" : "other"));
            } catch (IllegalStateException e) {
                System.out.println("FLIP_REFUSED");
            }
        }
        System.out.println("APP_COMPLETED");
    }

    private static String rebind(PathClassLoader loader, java.util.function.BiPredicate<Integer, String[]> guard) {
        try {
            loader.jbrAotSystemLoaderBinding(1, guard);
            return "accepted";
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "refused " + e.getClass().getSimpleName();
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
