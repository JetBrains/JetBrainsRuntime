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

package poc.lazy;

import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import com.intellij.util.lang.UrlClassLoader;
import jdk.test.whitebox.WhiteBox;

// Lazy installation scenarios; the install of poc.lazy.Base is paused by the VM (jdk.test.aot.restorePause)
// in the scenarios that test the first install. The paused thread requests the class through findLoadedClass under
// the class-loading lock of the name, as the loader's own lookups do; other requesters of that name block on the lock.
public class LazyApp {
    static final WhiteBox WB = WhiteBox.getWhiteBox();
    static final ClassLoader SCL = ClassLoader.getSystemClassLoader();
    static final Method FIND_LOADED;
    static final Method GET_LOCK;
    static {
        try {
            FIND_LOADED = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
            FIND_LOADED.setAccessible(true);
            GET_LOCK = ClassLoader.class.getDeclaredMethod("getClassLoadingLock", String.class);
            GET_LOCK.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static void main(String[] args) throws Throwable {
        String mode = args[0];
        switch (mode) {
        case "training" -> {
            for (String n : new String[] {"Base", "Sub", "Leaf", "Shared", "Api", "ChildFirst", "Iface", "Sub2", "Mid"}) {
                Class.forName("poc.lazy." + n, false, SCL);
            }
            System.out.println("Sub id " + new Sub().id());
            // array classes of a class of the set (archived with it): [Lpoc.lazy.Mid; and [[Lpoc.lazy.Mid;
            System.out.println("Mid[][] " + new Mid[1][1].getClass().getName());
            // -Dlazy.vtest=<WImpl.class>: the classes of the verification-constraint tests (lazy-app/vsrc, in the
            // JAR of PathClassLoaderAOTConstraintCheck only); WImpl is defined from bytes, outside the SYSTEM set
            String wimpl = System.getProperty("lazy.vtest");
            if (wimpl != null) {
                System.out.println("WIMPL " + defineFrom(wimpl).getName());
                for (String n : new String[] {"VBase", "VImpl", "VUser", "WBase", "WUser"}) {
                    Class.forName("poc.lazy." + n, false, SCL);
                }
                // linking verifies make(), which records "VImpl/WImpl must be subclass of VBase/WBase"
                Class.forName("poc.lazy.VUser", true, SCL);
                Class.forName("poc.lazy.WUser", true, SCL);
            }
        }
        case "basic" -> {
            Class<?> sub = Class.forName("poc.lazy.Sub", true, SCL);
            Class<?> base = sub.getSuperclass();
            System.out.println("BASIC id=" + ((Base) sub.getDeclaredConstructor().newInstance()).id()
                               + " shared=" + WB.isSharedClass(sub) + "/" + WB.isSharedClass(base)
                               + " loaderOk=" + (sub.getClassLoader() == SCL && base.getClassLoader() == SCL));
            System.out.println("ALIVE Base=" + WB.countAliveClasses("poc.lazy.Base") + " Sub=" + WB.countAliveClasses("poc.lazy.Sub")
                               + " Leaf=" + WB.countAliveClasses("poc.lazy.Leaf"));
        }
        case "same" -> {
            Req t1 = start(() -> findLoaded("poc.lazy.Base"));
            awaitPaused();
            Req t2 = start(() -> findLoaded("poc.lazy.Base"));                  // blocks on the lock of Base
            Req t3 = start(() -> Class.forName("poc.lazy.Base", false, SCL));   // blocks on the lock of Base
            awaitBlocked(t2.thread());
            awaitBlocked(t3.thread());
            release();
            Object a = result(t1), b = result(t2), c = result(t3);
            System.out.println("SAME same=" + (a == b && b == c) + " shared=" + WB.isSharedClass((Class<?>) a)
                               + " alive=" + WB.countAliveClasses("poc.lazy.Base"));
        }
        case "subsuper" -> {
            Req t1 = start(() -> findLoaded("poc.lazy.Sub"));   // installs Base first (through the loader), paused there
            awaitPaused();
            Req t2 = start(() -> findLoaded("poc.lazy.Base"));  // blocks on the lock of Base
            Req t3 = start(() -> findLoaded("poc.lazy.Sub"));   // blocks on the lock of Sub
            awaitBlocked(t2.thread());
            awaitBlocked(t3.thread());
            release();
            Class<?> sub1 = (Class<?>) result(t1), base = (Class<?>) result(t2), sub2 = (Class<?>) result(t3);
            System.out.println("SUBSUPER sameSub=" + (sub1 == sub2) + " superOk=" + (sub1.getSuperclass() == base)
                               + " shared=" + WB.isSharedClass(sub1) + "/" + WB.isSharedClass(base)
                               + " alive=" + WB.countAliveClasses("poc.lazy.Base") + "/" + WB.countAliveClasses("poc.lazy.Sub"));
        }
        case "bytes" -> {
            byte[] bytes = bytes("poc/lazy/Base.class");
            Req t1 = start(() -> findLoaded("poc.lazy.Base"));
            awaitPaused();
            // without the lock of Base, while t1 installs it (claimed under the lock): refused at once, no wait for t1
            // (the definer's locks are unknown); t1's install defines the name
            Object defined = result(start(() -> ((UrlClassLoader) SCL).consumeClassData("poc.lazy.Base", bytes)));
            release();
            Object installed = result(t1);
            WB.fullGC(); // a rejected duplicate is counted until the next safepoint cleans the deallocate list
            System.out.println("BYTES define=" + describe(defined) + " shared=" + WB.isSharedClass((Class<?>) installed)
                               + " forName=" + (Class.forName("poc.lazy.Base", false, SCL) == installed)
                               + " alive=" + WB.countAliveClasses("poc.lazy.Base"));
        }
        case "bytesfail" -> {
            // As bytes, but the paused install of Base then fails (test-only injection): the definition without the lock
            // was refused while that install held the claim, although no class is defined for the name afterwards
            byte[] bytes = bytes("poc/lazy/Base.class");
            Req t1 = start(() -> findLoaded("poc.lazy.Base"));
            awaitPaused();
            Object defined = result(start(() -> ((UrlClassLoader) SCL).consumeClassData("poc.lazy.Base", bytes)));
            release();
            Object installed = result(t1);
            System.out.println("BYTESFAIL define=" + describe(defined) + " install=" + describe(installed) + " "
                               + loadState("poc.lazy.Base"));
            Class<?> base = Class.forName("poc.lazy.Base", false, SCL);
            System.out.println("BYTESFAIL after shared=" + WB.isSharedClass(base) + " " + loadState("poc.lazy.Base"));
        }
        case "insert" -> {
            Req t1 = start(() -> findLoaded("poc.lazy.Base"));   // paused after the dictionary insert
            awaitPaused();
            // in the dictionary, not READY: found by name, linked, initialized and used without waiting
            Class<?> base = Class.forName("poc.lazy.Base", true, SCL);
            String id = ((Base) base.getDeclaredConstructor().newInstance()).id();
            boolean stillPaused = WB.aotCustomLoaderRestoreControl(0) == 1;
            // Sub resolves Base through the loader and finds it in the dictionary: installed without waiting
            Class<?> sub = (Class<?>) result(start(() -> findLoaded("poc.lazy.Sub")));
            stillPaused &= WB.aotCustomLoaderRestoreControl(0) == 1;
            release();
            Class<?> installed = (Class<?>) result(t1);
            System.out.println("INSERT used=" + id + " whilePaused=" + stillPaused + " same=" + (installed == base)
                               + " subOk=" + (sub.getSuperclass() == base) + " shared=" + WB.isSharedClass(base));
        }
        case "loadclass" -> {
            // Real loadClass/forName requests with overlapping hierarchies while the install of Base is paused.
            // The paused thread holds the class-loading locks of Mid, Sub and Base (it entered through loadClass(Mid)
            // and resolved the supertypes through the loader).
            Req mid = start(() -> Class.forName("poc.lazy.Mid", false, SCL));     // Mid -> Sub -> Base (paused)
            awaitPaused();
            Req sub = start(() -> SCL.loadClass("poc.lazy.Sub"));                 // blocks on the lock of Sub
            Req sub2 = start(() -> Class.forName("poc.lazy.Sub2", true, SCL));    // blocks on the lock of Base
            Req mid2 = start(() -> SCL.loadClass("poc.lazy.Mid"));                // blocks on the lock of Mid
            Req iface = start(() -> Class.forName("poc.lazy.Iface", false, SCL)); // independent: completes now
            awaitBlocked(sub.thread);
            awaitBlocked(sub2.thread);
            awaitBlocked(mid2.thread);
            Object ifaceEarly = result(iface);
            boolean pausedWhileIface = WB.aotCustomLoaderRestoreControl(0) == 1;
            release();
            Class<?> m = (Class<?>) result(mid), s = (Class<?>) result(sub), s2 = (Class<?>) result(sub2);
            Class<?> m2 = (Class<?>) result(mid2);
            System.out.println("LOADCLASS mid=" + (m == m2) + " chain=" + (m.getSuperclass() == s && s.getSuperclass() == s2.getSuperclass())
                               + " iface=" + (s2.getInterfaces()[0] == ifaceEarly) + " ifaceWhilePaused=" + pausedWhileIface
                               + " shared=" + WB.isSharedClass(m) + WB.isSharedClass(s) + WB.isSharedClass(s2)
                               + " alive=" + WB.countAliveClasses("poc.lazy.Base") + WB.countAliveClasses("poc.lazy.Sub")
                               + WB.countAliveClasses("poc.lazy.Mid") + " tag=" + ((Iface) s2.getDeclaredConstructor().newInstance()).tag());
        }
        case "loadclass2" -> {
            // The paused thread holds the class-loading lock of Base itself; a subclass request, a second
            // loadClass(Base) and a definition of the subclass from bytes run against it.
            byte[] subBytes = bytes("poc/lazy/Sub.class");
            Req base = start(() -> SCL.loadClass("poc.lazy.Base"));
            awaitPaused();
            Req sub = start(() -> Class.forName("poc.lazy.Sub", false, SCL));     // resolves Base: blocks on its lock
            // parsing the bytes of Sub resolves its super Base through loadClass(Base): blocks on the lock of Base
            Req define = start(() -> ((UrlClassLoader) SCL).consumeClassData("poc.lazy.Sub", subBytes));
            Req base2 = start(() -> SCL.loadClass("poc.lazy.Base"));              // blocks on the lock of Base
            awaitBlocked(sub.thread);
            awaitBlocked(define.thread);
            awaitBlocked(base2.thread);
            release();
            Class<?> b = (Class<?>) result(base), s = (Class<?>) result(sub), b2 = (Class<?>) result(base2);
            Object d = result(define);
            WB.fullGC();
            System.out.println("LOADCLASS2 base=" + (b == b2) + " superOk=" + (s.getSuperclass() == b)
                               + " define=" + describe(d) + " alive=" + WB.countAliveClasses("poc.lazy.Base")
                               + WB.countAliveClasses("poc.lazy.Sub"));
        }
        case "injectwait" -> {
            // The install of Base fails after its claim. The other requests continue through ordinary loading.
            // The failing thread holds the class-loading lock of Base: forName(Base) and loadClass of a subclass (which
            // resolves Base through the loader) block on that lock.
            Req base = start(() -> findLoaded("poc.lazy.Base"));
            awaitPaused();
            Req waiter = start(() -> {
                Object c = Class.forName("poc.lazy.Base", true, SCL);
                System.out.println("WAITER_CONTINUED " + c);
                return c;
            });
            Req subWaiter = start(() -> {
                Object c = SCL.loadClass("poc.lazy.Sub");
                System.out.println("WAITER_CONTINUED " + c);
                return c;
            });
            awaitBlocked(waiter.thread);
            awaitBlocked(subWaiter.thread);
            System.out.println("RELEASING");
            release();
            System.out.println("CLAIM_FAILURE " + describe(result(base)));
            System.out.println("CLAIM_RETRY " + describe(result(waiter)));
            System.out.println("CLAIM_SUB " + describe(result(subWaiter)));
        }
        case "loadfirst" -> {
            // The other order: Shared is loaded by the system loader first, then the child loader's call adds the
            // constraint; the conflict is reported to the caller.
            System.out.println("SHARED " + describe(call(() -> Class.forName("poc.lazy.Shared", false, SCL))));
            ClassLoader loader = new ChildFirst(new URL[] {Path.of(args[1]).toUri().toURL()}, SCL);
            System.out.println("CALLER " + describe(call(() -> Class.forName("poc.lazy.Caller", true, loader).getMethod("call").invoke(null))));
        }
        case "race" -> {
            // An install of Shared is paused (jdk.test.aot.restorePause: after-claim, before-define or after-insert);
            // then a constraint for (Shared, system loader) is added with the child's own Shared. args[2]: none (no
            // constraint entry before the request) or empty (an entry without a class, from Caller2); args[3]: the
            // side of the system loader in the added constraint: callee (the child's Caller calls Api.take(Shared),
            // system loader = loader2) or caller (a lookup of the system loader resolves ChildApi.take(Shared) of
            // the child loader, system loader = loader1).
            ClassLoader loader = new ChildFirst(new URL[] {Path.of(args[1]).toUri().toURL()}, SCL);
            if (args[2].equals("empty")) {
                System.out.println("CALLER2 " + describe(call(() -> Class.forName("poc.lazy.Caller2", true, loader).getMethod("call").invoke(null))));
            }
            System.out.println("STATE_BEFORE_REQUEST constraint=" + WB.aotCustomLoaderConstraintState("poc.lazy.Shared"));
            Req shared = start(() -> findLoaded("poc.lazy.Shared"));
            awaitPaused();
            System.out.println("STATE_AT_PAUSE constraint=" + WB.aotCustomLoaderConstraintState("poc.lazy.Shared")
                               + " class=0x" + Integer.toHexString(WB.aotCustomLoaderClassState("poc.lazy.Shared")));
            System.out.println("CONFLICT " + describe(call(() -> conflict(loader, args[3]))));
            System.out.println("STATE_AFTER_CONFLICT constraint=" + WB.aotCustomLoaderConstraintState("poc.lazy.Shared"));
            System.out.println("RELEASING");
            release();
            System.out.println("SHARED " + describe(result(shared)));
            System.out.println("STATE_AFTER_REQUEST class=0x" + Integer.toHexString(WB.aotCustomLoaderClassState("poc.lazy.Shared")));
            for (int i = 1; i <= 2; i++) {
                System.out.println("REQUEST" + i + " " + describe(call(() -> Class.forName("poc.lazy.Shared", false, SCL))));
            }
            System.out.println("CONFLICT_AGAIN " + describe(call(() -> conflict(loader, args[3]))));
        }
        case "bindfailwaiters" -> {
            // The install of Shared is paused after its claim; a conflicting constraint is added; two more
            // requesters wait for the claim. The binding fails for each of them in turn: all three get the
            // LinkageError, the class goes back to ARCHIVED and a later request fails the same way.
            ClassLoader loader = new ChildFirst(new URL[] {Path.of(args[1]).toUri().toURL()}, SCL);
            Req shared = start(() -> findLoaded("poc.lazy.Shared"));
            awaitPaused();
            System.out.println("CONFLICT " + describe(call(() -> conflict(loader, "callee"))));
            Req waiter1 = start(() -> Class.forName("poc.lazy.Shared", false, SCL));   // blocks on the lock of Shared
            Req waiter2 = start(() -> findLoaded("poc.lazy.Shared"));                  // blocks on the lock of Shared
            awaitBlocked(waiter1.thread);
            awaitBlocked(waiter2.thread);
            System.out.println("RELEASING");
            release();
            System.out.println("SHARED " + describe(result(shared)));
            System.out.println("WAITER1 " + describe(result(waiter1)));
            System.out.println("WAITER2 " + describe(result(waiter2)));
            System.out.println("STATE_AFTER class=0x" + Integer.toHexString(WB.aotCustomLoaderClassState("poc.lazy.Shared"))
                               + " waiters=" + WB.aotCustomLoaderRestoreControl(2));
            System.out.println("REQUEST1 " + describe(call(() -> Class.forName("poc.lazy.Shared", false, SCL))));
        }
        case "gcbind" -> {
            // During a before-define pause of Shared (restored, on the CLD list, not defined), a throwaway loader adds
            // a constraint with the system loader (Caller2, no class on either side), then becomes unreachable; a
            // class unloading GC purges the constraint (run with VerifyBeforeGC/VerifyAfterGC on debug builds).
            Req shared = start(() -> findLoaded("poc.lazy.Shared"));
            awaitPaused();
            System.out.println("STATE_AT_PAUSE constraint=" + WB.aotCustomLoaderConstraintState("poc.lazy.Shared"));
            System.out.println("THROWAWAY " + describe(call(() -> throwawayCaller2(args[1]))));
            System.out.println("STATE_BEFORE_GC constraint=" + WB.aotCustomLoaderConstraintState("poc.lazy.Shared"));
            WB.fullGC();
            System.out.println("STATE_AFTER_GC constraint=" + WB.aotCustomLoaderConstraintState("poc.lazy.Shared")
                               + " caller2alive=" + WB.countAliveClasses("poc.lazy.Caller2"));
            System.out.println("RELEASING");
            release();
            System.out.println("SHARED " + describe(result(shared)));
            WB.fullGC();
            System.out.println("STATE_AFTER class=0x" + Integer.toHexString(WB.aotCustomLoaderClassState("poc.lazy.Shared")));
            ClassLoader loader = new ChildFirst(new URL[] {Path.of(args[1]).toUri().toURL()}, SCL);
            System.out.println("CALLER " + describe(call(() -> Class.forName("poc.lazy.Caller", true, loader).getMethod("call").invoke(null))));
        }
        case "constraint" -> {
            URL child = Path.of(args[1]).toUri().toURL();
            ClassLoader loader = new ChildFirst(new URL[] {child}, SCL);
            Object r = Class.forName("poc.lazy.Caller", true, loader).getMethod("call").invoke(null);
            System.out.println("CALLER " + r);
            for (int i = 1; i <= 2; i++) {
                System.out.println("REQUEST" + i + " " + describe(call(() -> Class.forName("poc.lazy.Shared", false, SCL))));
            }
        }
        case "cflh" -> {
            // A JVMTI agent attached after the binding enables ClassFileLoadHook (args[2]: agent library, args[3]:
            // agent options); then a class of the set that is not installed yet is requested (args[4], default Leaf).
            String cls = args.length > 4 ? args[4] : "poc.lazy.Leaf";
            attach(args[2], args[3]);
            Object r = call(() -> Class.forName(cls, false, SCL));
            System.out.println("CFLH_REQUEST " + describe(r));
            System.out.println("CFLH_STATE " + loadState(cls));
            if (r instanceof Class<?> c) {
                System.out.println("CFLH_USE " + use(c));
            }
        }
        case "cflhfail" -> {
            // An agent attached after the start transforms Leaf into bytes whose define fails (invalid class file,
            // missing supertype, or an injected failure in ClassLoader.addClass); then Leaf is requested twice.
            attach(args[2], args[3]);
            System.out.println("FIRST " + describe(call(() -> Class.forName("poc.lazy.Leaf", false, SCL))));
            System.out.println("STATE1 " + loadState("poc.lazy.Leaf"));
            Object second = call(() -> Class.forName("poc.lazy.Leaf", false, SCL));
            System.out.println("SECOND " + describe(second));
            WB.fullGC();
            System.out.println("STATE2 " + loadState("poc.lazy.Leaf") + " " + info("poc.lazy.Leaf"));
            if (second instanceof Class<?> c) {
                System.out.println("USE " + use(c));
            }
        }
        case "cflhconcurrent" -> {
            // A slow hook (agent "slow") for Leaf: a second requester arrives while the first one is in the hook.
            attach(args[2], "slow");
            Req first = start(() -> Class.forName("poc.lazy.Leaf", false, SCL));
            waitFor(() -> WB.aotCustomLoaderClassState("poc.lazy.Leaf") >> 8 == 4, "the first request in the hook (withdrawn)");
            Req second = start(() -> Class.forName("poc.lazy.Leaf", false, SCL));
            awaitBlocked(second.thread);
            Object a = result(first), b = result(second);
            System.out.println("CONCURRENT " + describe(a) + " / " + describe(b) + " same=" + (a == b)
                               + " " + loadState("poc.lazy.Leaf"));
        }
        case "deepforname", "deepforname-retry" -> {
            // Vary the stack left for Class.forName. The lazy case retries only after unwinding the stack.
            pad = args.length > 1 ? Integer.parseInt(args[1]) : 0;
            boolean retryNearLimit = mode.equals("deepforname");
            Object r;
            try {
                r = deepForName(0, retryNearLimit);
            } catch (StackOverflowError e) {
                if (retryNearLimit) {
                    throw e;
                }
                // Withdrawal can send the next request through first-time initialization of loader code.
                // Let the exhausted frames unwind before exercising the byte-loading fallback.
                soes++;
                r = Class.forName("poc.lazy.Leaf", false, SCL);
            }
            System.out.println("DEEP_FORNAME " + describe(r) + " soes=" + (soes > 0 ? "some" : "none"));
        }
        case "deepstack" -> {
            // Exercise the VM install through findLoadedClass. Retry one frame higher after a StackOverflowError.
            Object r = deep(0);
            System.out.println("DEEP_REQUEST " + describe(r) + " soes=" + (soes > 0 ? "some" : "none"));
        }
        case "vdeps" -> {
            // LazyApp is linked (it runs); its verification constraint names poc.lazy.ChildFirst (a set class,
            // "must be subclass of java.lang.ClassLoader"). Is ChildFirst loaded now? Counted on the CLD lists, without
            // a request (findLoadedClass would install it lazily).
            System.out.println("VDEPS ChildFirst alive=" + WB.countAliveClasses("poc.lazy.ChildFirst")
                               + " state=0x" + Integer.toHexString(WB.aotCustomLoaderClassState("poc.lazy.ChildFirst")));
        }
        case "vlink" -> {
            // Linking the prelinked VUser checks its verification constraint "VImpl must be subclass of VBase":
            // VImpl (not a supertype of VUser) is loaded by the link, not by a use.
            System.out.println("VLINK_BEFORE " + loadState("poc.lazy.VImpl"));
            System.out.println("VLINK " + describe(call(() -> Class.forName("poc.lazy.VUser", true, SCL))));
            System.out.println("VLINK_AFTER " + loadState("poc.lazy.VImpl"));
        }
        case "wlink" -> {
            // WImpl defined from args[1] (compatible or not with WBase), then WUser linked twice.
            System.out.println("DEFINE " + describe(call(() -> defineFrom(args[1]))));
            Object first = call(() -> Class.forName("poc.lazy.WUser", true, SCL));
            System.out.println("WLINK1 " + describe(first));
            Object second = call(() -> Class.forName("poc.lazy.WUser", true, SCL));
            System.out.println("WLINK2 " + describe(second));
            System.out.println("WUSER " + loadState("poc.lazy.WUser"));
            if (second instanceof Class<?> c) {
                System.out.println("WMAKE " + c.getMethod("make").invoke(null).getClass().getName());
            }
        }
        case "vagent" -> {
            // Install VUser without linking it before enabling the hook. VImpl is still uninstalled.
            findLoaded("poc.lazy.VUser");
            // Prepared for the late-JVMTI package: an agent attached after the start replaces VImpl by an
            // incompatible class (args[3]: its class file); then VUser is linked.
            String jcmd = Path.of(System.getProperty("java.home"), "bin", "jcmd").toString();
            Process p = new ProcessBuilder(jcmd, Long.toString(ProcessHandle.current().pid()), "JVMTI.agent_load",
                                           args[2], "replace:poc/lazy/VImpl:" + args[3]).inheritIO().start();
            System.out.println("JCMD exit " + p.waitFor());
            Object user = call(() -> Class.forName("poc.lazy.VUser", true, SCL));
            System.out.println("VAGENT_LINK " + describe(user));
            if (user instanceof Class<?> c) {
                System.out.println("VAGENT_TAG " + describe(call(() -> {
                    Object v = c.getMethod("make").invoke(null);
                    return (String) v.getClass().getMethod("tag").invoke(v);
                })));
            }
            System.out.println("VAGENT_VIMPL " + describe(call(() -> Class.forName("poc.lazy.VImpl", false, SCL))));
        }
        case "redef" -> {
            // Redefinition of installed classes of the set before their archived subtypes are installed. args[1]: the
            // native library (libLazyRedefine), args[2]: variant, args[3]: directory with the redefined class files.
            System.load(args[1]);
            String dir = args[3];
            switch (args[2]) {
            case "base" -> {
                System.out.println("BASE " + new Base().id());
                System.out.println("REDEFINE Base " + redefine(Base.class, readFile(dir + "/poc/lazy/Base.class")));
                System.out.println("BASE " + new Base().id());
                System.out.println("BEFORE Sub " + loadState("poc.lazy.Sub") + " Sub2 " + loadState("poc.lazy.Sub2")
                                   + " Mid " + loadState("poc.lazy.Mid"));
                // Sub.id(): archived invokespecial entry to Base.id; Sub2: inherited id() through its archived vtable
                System.out.println("SUB " + ((Base) newInstance("poc.lazy.Sub")).id());
                System.out.println("SUB2 " + ((Base) newInstance("poc.lazy.Sub2")).id());
                System.out.println("MID " + ((Base) newInstance("poc.lazy.Mid")).id());
                System.out.println("OLD Sub " + oldMethods("poc.lazy.Sub") + " Sub2 " + oldMethods("poc.lazy.Sub2")
                                   + " Mid " + oldMethods("poc.lazy.Mid"));
            }
            case "iface" -> {
                Class.forName("poc.lazy.Iface", true, SCL);
                System.out.println("REDEFINE Iface " + redefine(Iface.class, readFile(dir + "/poc/lazy/Iface.class")));
                // Sub2 implements Iface: the default method through its archived itable / default methods
                System.out.println("SUB2_TAG " + ((Iface) newInstance("poc.lazy.Sub2")).tag());
                System.out.println("OLD Sub2 " + oldMethods("poc.lazy.Sub2"));
            }
            case "object" -> {
                // a retransformation of java.lang.Object (bytes unchanged: new method versions) before the archived
                // array classes of Mid are restored with Mid
                System.out.println("RETRANSFORM Object " + retransform(Object.class));
                Object[][] array = (Object[][]) java.lang.reflect.Array.newInstance(Class.forName("poc.lazy.Mid", true, SCL), 1, 1);
                System.out.println("ARRAY " + array.getClass().getName() + " hash=" + (array.hashCode() == System.identityHashCode(array)));
                System.out.println("OLD Mid " + oldMethods("poc.lazy.Mid"));
            }
            case "during" -> {
                // Base redefined while the install of Sub is paused in its restore (on the CLD list, no mirror yet):
                // the redefinition's safepoint walks the partially restored Sub
                System.out.println("BASE " + new Base().id());
                Req sub = start(() -> Class.forName("poc.lazy.Sub", false, SCL));
                awaitPaused();
                System.out.println("PAUSED Sub " + info("poc.lazy.Sub"));
                System.out.println("REDEFINE Base " + redefine(Base.class, readFile(dir + "/poc/lazy/Base.class")));
                release();
                System.out.println("SUB_REQUEST " + describe(result(sub)));
                System.out.println("SUB " + ((Base) newInstance("poc.lazy.Sub")).id());
                System.out.println("OLD Sub " + oldMethods("poc.lazy.Sub"));
            }
            default -> throw new IllegalArgumentException(args[2]);
            }
            // The redefinition checks the classes still present on the CLD lists.
            System.out.println("REDEFINE_AGAIN Base " + redefine(Base.class, readFile(dir + "/poc/lazy/Base.class")));
        }
        case "agentapp" -> {
            // Run with a startup agent: the classes of the set in use, and where they come from.
            System.out.println("AGENT_APP sub=" + new Sub().id() + " sub2=" + new Sub2().tag() + " " + loadState("poc.lazy.Sub")
                               + " leaf=" + Class.forName("poc.lazy.Leaf", false, SCL).getName());
        }
        case "recordconstraint" -> {
            // Training: linking Recorder (it overrides Object.toString) records a loader constraint of Recorder; with
            // -Djdk.test.aot.invalidateBeforeConstraint=poc.lazy.Recorder the record is invalidated in between the
            // classification of Recorder's loader and the recording of that constraint.
            System.out.println("RECORDER " + new Recorder() + " " + Class.forName("poc.lazy.Base", false, SCL).getName());
        }
        case "concurrentmutation" -> {
            // Training: 16 threads change the transformer of the system loader at once (overlapping invalidations of
            // the record); then the classes of the set are used as in the training run.
            int n = 16;
            java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(n);
            java.util.List<Req> reqs = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                reqs.add(start(() -> {
                    barrier.await();
                    ((com.intellij.util.lang.PathClassLoader) SCL).setTransformer((l, name, bytes) -> null);
                    return "set";
                }));
            }
            int done = 0;
            for (Req r : reqs) {
                done += "set".equals(result(r)) ? 1 : 0;
            }
            System.out.println("MUTATIONS " + done + " " + new Sub().id() + " " + new Recorder());
        }
        case "monitororder" -> {
            // Agent args[2] with "gatefirst:poc/lazy/Base": the first hook of Base waits for hookGate, then requests
            // Base through loadClass on the same thread. args[3]: how B enters, "sub" (loadClass(Sub), Base as its
            // supertype) or "has" (UrlClassLoader.hasLoadedClass(Base), no class-loading lock). Then A requests Base
            // through loadClass. The outcomes must be those of ordinary loading, without a deadlock.
            attach(args[2], "gatefirst:poc/lazy/Base");
            boolean viaSub = args[3].equals("sub");
            Req b = start(viaSub ? () -> Class.forName("poc.lazy.Sub", false, SCL)
                                 : () -> ((UrlClassLoader) SCL).hasLoadedClass("poc.lazy.Base"));
            if (viaSub) {
                waitFor(() -> hookWaiting, "B in the hook of Base");
            } else {
                System.out.println("MONITORORDER B " + describe(result(b)));
            }
            Req a = start(() -> Class.forName("poc.lazy.Base", false, SCL));
            if (viaSub) {
                awaitBlocked(a.thread());                // on the class-loading lock of Base, held by B
            } else {
                waitFor(() -> hookWaiting, "A in the hook of Base");
            }
            hookGate = true;
            Object ra = result(a), rb = result(b);
            System.out.println("MONITORORDER A " + describe(ra));
            System.out.println("MONITORORDER B " + describe(rb));
            if (ra instanceof Class<?> c) {
                System.out.println("MONITORORDER Base shared=" + WB.isSharedClass(c));
            }
        }
        case "directhook" -> {
            // Agent args[2] with option args[3] attached after the binding; then Base is defined from bytes under its
            // class-loading lock: args[4] "same" (its class file), "malformed", or "file:<class file>".
            attach(args[2], args[3]);
            byte[] bytes = args[4].equals("same") ? bytes("poc/lazy/Base.class")
                         : args[4].equals("malformed") ? "not a class file".getBytes()
                         : readFile(args[4].substring(5));
            // args[5]: a JFR recording file (jdk.ClassDefine), optional
            jdk.jfr.Recording recording = null;
            if (args.length > 5) {
                recording = new jdk.jfr.Recording();
                recording.enable("jdk.ClassDefine");
                recording.start();
            }
            Object r = call(() -> {
                synchronized (GET_LOCK.invoke(SCL, "poc.lazy.Base")) {
                    return ((UrlClassLoader) SCL).consumeClassData("poc.lazy.Base", bytes);
                }
            });
            if (recording != null) {
                recording.stop();
                recording.dump(Path.of(args[5]));
            }
            System.out.println("DIRECTHOOK " + describe(r) + " shared=" + (r instanceof Class<?> c && WB.isSharedClass(c))
                               + " " + loadState("poc.lazy.Base"));
            if (r instanceof Class<?> base) {
                // a subtype of the set loaded after the definition: its supertype is the defined class
                Class<?> sub = Class.forName("poc.lazy.Sub", false, SCL);
                System.out.println("SUBAFTER superOk=" + (sub.getSuperclass() == base) + " shared=" + WB.isSharedClass(sub)
                                   + " " + loadState("poc.lazy.Sub"));
            } else {
                // the failed definition left the name to the loader
                Class<?> base = Class.forName("poc.lazy.Base", false, SCL);
                System.out.println("BASEAFTER shared=" + WB.isSharedClass(base) + " " + loadState("poc.lazy.Base"));
            }
        }
        case "unlockeddefine" -> {
            // Base is defined from its class file without its class-loading lock, before any other lookup, by args[2]:
            // "lookup" (MethodHandles.Lookup.defineClass in poc.lazy), "jni" (JNI DefineClass, args[3]: the
            // libJniDefineClass library) or "classloader" (ClassLoader.defineClass); then Sub, a subtype of the set,
            // is requested.
            // args[4], args[5] (optional): an agent library and its options, attached before the definition.
            String api = args[2];
            if (api.equals("jni")) {
                System.load(args[3]);
            }
            if (args.length > 5) {
                attach(args[4], args[5]);
            }
            byte[] bytes = bytes("poc/lazy/Base.class");
            Object r = call(() -> defineUnlocked(api, "poc.lazy.Base", bytes));
            System.out.println("UNLOCKED " + api + " " + describe(r) + " shared=" + (r instanceof Class<?> c && WB.isSharedClass(c))
                               + " " + loadState("poc.lazy.Base"));
            WB.fullGC();
            System.out.println("UNLOCKED_GC " + loadState("poc.lazy.Base") + " " + info("poc.lazy.Base"));
            Class<?> base = Class.forName("poc.lazy.Base", false, SCL);
            Class<?> sub = Class.forName("poc.lazy.Sub", false, SCL);
            System.out.println("UNLOCKED_AFTER same=" + (r == base) + " baseShared=" + WB.isSharedClass(base)
                               + " superOk=" + (sub.getSuperclass() == base)
                               + " subShared=" + WB.isSharedClass(sub) + " sub " + loadState("poc.lazy.Sub") + " use=" + use(sub));
        }
        case "resetsame" -> {
            // ClassPath.reset with the files it has (the registered search order kept): the mutation guard compares
            // the new search order with the registered one, entry by entry.
            com.intellij.util.lang.ClassPath cp = ((UrlClassLoader) SCL).getClassPath();
            java.util.List<Path> files = cp.getFiles();
            cp.reset(files);
            System.out.println("RESET_SAME " + files);
        }
        case "directdefine" -> {
            // Definitions from bytes before any lookup: of Base without its class-loading lock, of Sub under its lock.
            byte[] baseBytes = bytes("poc/lazy/Base.class"), subBytes = bytes("poc/lazy/Sub.class");
            Object unlocked = call(() -> ((UrlClassLoader) SCL).consumeClassData("poc.lazy.Base", baseBytes));
            System.out.println("DIRECT unlocked " + describe(unlocked) + " " + loadState("poc.lazy.Base"));
            Object locked = call(() -> {
                synchronized (GET_LOCK.invoke(SCL, "poc.lazy.Sub")) {
                    return ((UrlClassLoader) SCL).consumeClassData("poc.lazy.Sub", subBytes);
                }
            });
            System.out.println("DIRECT locked " + describe(locked) + " " + loadState("poc.lazy.Sub"));
            Class<?> base = Class.forName("poc.lazy.Base", false, SCL), sub = Class.forName("poc.lazy.Sub", false, SCL);
            System.out.println("DIRECT after base shared=" + WB.isSharedClass(base) + " sub shared=" + WB.isSharedClass(sub)
                               + " superOk=" + (sub.getSuperclass() == base) + " unlockedSame=" + (unlocked == base)
                               + " lockedSame=" + (locked == sub));
        }
        case "intellijpaths" -> {
            // The class-defining paths of the IntelliJ system loader used by the IDE besides loadClass:
            // UrlClassLoader.loadClassWithPrecomputedMeta (PluginClassLoader asks it for platform classes; it holds the
            // lock of the name around findLoadedClass and the definition), and an unlocked consumeClassData of a
            // generated name after loadClass failed (ServiceProxyGenerator); args[3]: class file of poc.lazy.Generated.
            String noExt = "poc/lazy/Leaf";
            long hash = com.intellij.util.lang.ClasspathCache.getPackageNameHash(noExt, noExt.lastIndexOf('/'));
            Object leaf = call(() -> ((UrlClassLoader) SCL).loadClassWithPrecomputedMeta("poc.lazy.Leaf", noExt + ".class", noExt, hash));
            System.out.println("PATHS precomputed " + describe(leaf) + " shared=" + (leaf instanceof Class<?> c && WB.isSharedClass(c))
                               + " " + loadState("poc.lazy.Leaf"));
            System.out.println("PATHS generated loadClass " + describe(call(() -> SCL.loadClass("poc.lazy.Generated"))));
            byte[] generated = readFile(args[3]);
            Object g = call(() -> ((UrlClassLoader) SCL).consumeClassData("poc.lazy.Generated", generated));
            System.out.println("PATHS generated consumeClassData " + describe(g) + " " + loadState("poc.lazy.Generated"));
        }
        case "unlockedlookup" -> {
            // UrlClassLoader.hasLoadedClass and findLoadedClass without the lock, before and after a load of Leaf.
            System.out.println("UNLOCKED before has=" + ((UrlClassLoader) SCL).hasLoadedClass("poc.lazy.Leaf")
                               + " find=" + findLoadedUnlocked("poc.lazy.Leaf") + " " + loadState("poc.lazy.Leaf"));
            Class<?> leaf = Class.forName("poc.lazy.Leaf", false, SCL);
            System.out.println("UNLOCKED after has=" + ((UrlClassLoader) SCL).hasLoadedClass("poc.lazy.Leaf")
                               + " find=" + (findLoadedUnlocked("poc.lazy.Leaf") == leaf) + " " + loadState("poc.lazy.Leaf"));
        }
        case "classloadreq" -> {
            // With -agentpath:libClassLoadRequest=poc/lazy/Base:poc.lazy.Sub2: the ClassLoad callback of Base (after
            // the dictionary update, before the install is complete) requests its subtype Sub2.
            Class.forName("poc.lazy.Base", false, SCL);
            System.out.println("CLASSLOADREQ Base " + loadState("poc.lazy.Base") + " Sub2 " + loadState("poc.lazy.Sub2"));
        }
        case "classloadthrow" -> {
            String name = "poc.lazy.Base";
            try {
                Class.forName(name, false, SCL);
                throw new AssertionError("ClassLoad exception did not reach the caller");
            } catch (IllegalStateException e) {
                System.out.println("CLASSLOAD_THROW " + e);
            }
            if (!(findLoadedUnlocked(name) instanceof Class<?> defined) || defined.getClassLoader() != SCL) {
                throw new AssertionError("ClassLoad failure removed the class from the dictionary");
            }
            System.out.println("CLASSLOAD_RETAINED shared=" + WB.isSharedClass(defined) + " " + loadState(name));
            WB.fullGC();
            Class<?> afterGC = Class.forName(name, false, SCL);
            if (afterGC != defined) {
                throw new AssertionError("The class changed after GC");
            }
            System.out.println("CLASSLOAD_AFTER_GC shared=" + WB.isSharedClass(afterGC) + " use=" + use(afterGC));
        }
        case "jdwp" -> {
            // Run under a debugger (JDWP): it stops at a breakpoint in Sub.id() and continues.
            System.out.println("JDWP " + new Sub().id() + " " + loadState("poc.lazy.Sub"));
        }
        case "asyncwithdraw" -> {
            // The agent interrupts addClass after the append but before dictionary insertion.
            Object[] first = new Object[1];
            Thread t = new Thread(() -> first[0] = call(() -> Class.forName("poc.lazy.Leaf", false, SCL)), "async-target");
            t.start();
            t.join();
            System.out.println("FIRST " + describe(first[0]));
            WB.fullGC();
            System.out.println("CLEANUP " + info("poc.lazy.Leaf"));
            Class<?> leaf = Class.forName("poc.lazy.Leaf", false, SCL);
            System.out.println("RETRY " + describe(leaf) + " shared=" + WB.isSharedClass(leaf));
        }
        case "retry" -> {
            // The first installation fails. Waiting requesters or the next request use the ordinary definition path.
            // A GC between attempts also checks cleanup of the withdrawn class and its archived arrays.
            String cls = args[1];
            int waiters = Integer.parseInt(args[2]);
            if (waiters > 0) {
                java.util.List<Req> reqs = new java.util.ArrayList<>();
                reqs.add(start(() -> findLoaded(cls)));
                awaitPaused();
                for (int i = 0; i < waiters; i++) {
                    reqs.add(start(() -> Class.forName(cls, false, SCL)));
                }
                for (int i = 1; i <= waiters; i++) {
                    awaitBlocked(reqs.get(i).thread);                   // on the lock of the class
                }
                System.out.println("RELEASING");
                release();
                for (Req r : reqs) {
                    System.out.println("RESULT " + describe(result(r)));
                }
            } else {
                System.out.println("FIRST " + describe(call(() -> findLoaded(cls))));
            }
            System.out.println("STATE_BETWEEN class=0x" + Integer.toHexString(WB.aotCustomLoaderClassState(cls)));
            if (args[3].equals("gc")) {
                WB.fullGC();
                System.out.println("GC_BETWEEN done");
                System.out.println("CLEANUP " + info(cls));
            }
            Object again = call(() -> Class.forName(cls, true, SCL));
            System.out.println("RETRY " + describe(again));
            System.out.println("STATE_AFTER class=0x" + Integer.toHexString(WB.aotCustomLoaderClassState(cls) >> 8)
                               + " alive=" + WB.countAliveClasses(cls) + "/" + WB.countAliveClasses("[L" + cls + ";")
                               + "/" + WB.countAliveClasses("[[L" + cls + ";"));
            if (again instanceof Class<?> c) {
                System.out.println("RETRY_SHARED " + WB.isSharedClass(c));
                Object o = c.getDeclaredConstructor().newInstance();
                Object array = java.lang.reflect.Array.newInstance(c, 1, 1);
                System.out.println("USE " + (o instanceof Base b ? b.id() : o.getClass().getName()) + " "
                                   + array.getClass().getName() + " loader=" + (c.getClassLoader() == SCL));
            }
        }
        default -> throw new IllegalArgumentException(mode);
        }
        System.out.println("LAZY_APP_COMPLETED " + mode);
    }

    // Adds a loader constraint on poc.lazy.Shared between the child loader and the system loader, with the
    // child's Shared loaded first: the system loader as loader2 (callee) or as loader1 (caller).
    static Object conflict(ClassLoader loader, String side) throws Exception {
        if (side.equals("callee")) {
            return Class.forName("poc.lazy.Caller", true, loader).getMethod("call").invoke(null);
        }
        Class<?> api = Class.forName("poc.lazy.ChildApi", true, loader);
        MethodType type = MethodType.fromMethodDescriptorString("(Lpoc/lazy/Shared;)Ljava/lang/String;", loader);
        MethodHandle take = MethodHandles.lookup().findStatic(api, "take", type);
        try {
            return (String) take.invoke((Object) null);
        } catch (Error | Exception e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    static int soes;

    static Object deep(int depth) throws Exception {
        try {
            return deep(depth + 1);
        } catch (StackOverflowError e) {
            try {
                Object c = findLoaded("poc.lazy.Leaf");
                if (c == null) {
                    throw new AssertionError("findLoadedClass of a class of the set returned null");
                }
                return c;
            } catch (java.lang.reflect.InvocationTargetException ite) {
                if (ite.getCause() instanceof StackOverflowError again) {
                    soes++;
                    throw again;
                }
                throw ite;
            } catch (StackOverflowError again) {
                soes++;
                throw again;
            }
        }
    }

    static int pad;
    // The monitor-order test releases the agent after the other request reaches the loading lock.
    static volatile boolean hookGate;
    static volatile boolean hookWaiting; // set by the agent when its hook starts waiting for hookGate
    static Object padded(int n) throws Exception {
        return n == 0 ? Class.forName("poc.lazy.Leaf", false, SCL) : padded(n - 1);
    }

    static Object deepForName(int depth, boolean retryNearLimit) throws Exception {
        try {
            return deepForName(depth + 1, retryNearLimit);
        } catch (StackOverflowError e) {
            try {
                if (!retryNearLimit && soes != 0) {
                    throw e;
                }
                return padded(pad);
            } catch (StackOverflowError again) {
                soes++;
                throw again;
            }
        }
    }

    static Object throwawayCaller2(String childJar) throws Exception {
        ClassLoader loader = new ChildFirst(new URL[] {Path.of(childJar).toUri().toURL()}, SCL);
        return Class.forName("poc.lazy.Caller2", true, loader).getMethod("call").invoke(null);
    }

    static native int redefine(Class<?> c, byte[] bytes);

    // old or obsolete methods in an archived class of the set (WhiteBox; "n/a" without the set)
    static String oldMethods(String name) {
        int r = WB.aotCustomLoaderOldMethods(name);
        return r < 0 ? "n/a" : "0x" + Integer.toHexString(r);
    }
    static native int retransform(Class<?> c);

    static byte[] readFile(String file) throws Exception {
        return java.nio.file.Files.readAllBytes(Path.of(file));
    }

    static Object newInstance(String name) throws Exception {
        return Class.forName(name, true, SCL).getDeclaredConstructor().newInstance();
    }

    static void attach(String lib, String options) throws Exception {
        String jcmd = Path.of(System.getProperty("java.home"), "bin", "jcmd").toString();
        Process p = new ProcessBuilder(jcmd, Long.toString(ProcessHandle.current().pid()), "JVMTI.agent_load",
                                       lib, options).inheritIO().start();
        System.out.println("JCMD exit " + p.waitFor());
    }

    static String use(Class<?> c) throws Exception {
        Object o = c.getDeclaredConstructor().newInstance();
        return o instanceof Base b ? b.id() : o.getClass().getName();
    }

    // Defines a class in the system loader from a class file (ClassLoader.defineClass, java.lang opened).
    static Class<?> defineFrom(String file) throws Exception {
        byte[] b = java.nio.file.Files.readAllBytes(Path.of(file));
        MethodHandle define = MethodHandles.privateLookupIn(ClassLoader.class, MethodHandles.lookup())
            .findVirtual(ClassLoader.class, "defineClass",
                         MethodType.methodType(Class.class, String.class, byte[].class, int.class, int.class));
        try {
            return (Class<?>) define.invoke(SCL, (String) null, b, 0, b.length);
        } catch (Error | Exception e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    // Whether a class is on a CLD list (WhiteBox, no load) and, for a class of the set, its restore state and
    // init_state (WhiteBox.aotCustomLoaderClassState; -1 without the set).
    static String loadState(String name) {
        return "alive=" + WB.countAliveClasses(name) + " state=0x" + Integer.toHexString(WB.aotCustomLoaderClassState(name));
    }

    // WhiteBox visibility bits of an archived class of the set (see WhiteBox.aotCustomLoaderClassInfo); -1 off.
    static String info(String name) {
        int i = WB.aotCustomLoaderClassInfo(name);
        if (i < 0) {
            return "info=none";
        }
        return "cldList=" + ((i & 1) != 0) + " mirror=" + ((i & 2) != 0) + " loaded=" + ((i & 4) != 0)
               + " dictionary=" + ((i & 8) != 0) + " hierarchy=" + ((i & 16) != 0);
    }

    // findLoadedClass under the class-loading lock of the name, as the loader's own lookups (loadClass,
    // loadClassWithPrecomputedMeta): with the lazy set it installs the archived class.
    static Object findLoaded(String name) throws Exception {
        synchronized (GET_LOCK.invoke(SCL, name)) {
            return FIND_LOADED.invoke(SCL, name);
        }
    }

    // findLoadedClass without that lock (as UrlClassLoader.hasLoadedClass): never installs, as an ordinary loader's
    // findLoadedClass never defines.
    static Object findLoadedUnlocked(String name) throws Exception {
        return FIND_LOADED.invoke(SCL, name);
    }

    record Req(FutureTask<Object> task, Thread thread) {}

    static Req start(Callable<Object> c) {
        FutureTask<Object> t = new FutureTask<>(() -> call(c));
        Thread thread = new Thread(t);
        thread.setDaemon(true);
        thread.start();
        return new Req(t, thread);
    }

    // A deadlock is reported, not hidden: on timeout all stacks are printed and the VM exits with 3.
    static Object result(Req r) throws Exception {
        try {
            return r.task.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            System.out.println("DEADLOCK_SUSPECTED waiting for " + r.thread.getName());
            long[] ids = java.lang.management.ManagementFactory.getThreadMXBean().findDeadlockedThreads();
            System.out.println("JAVA_MONITOR_DEADLOCK " + (ids == null ? "none" : java.util.Arrays.toString(ids)));
            for (var entry : Thread.getAllStackTraces().entrySet()) {
                System.out.println("THREAD " + entry.getKey().getName() + " " + entry.getKey().getState());
                for (StackTraceElement f : entry.getValue()) {
                    System.out.println("    at " + f);
                }
            }
            System.exit(3);
            return null;
        }
    }

    static void awaitBlocked(Thread t) throws InterruptedException {
        waitFor(() -> t.getState() == Thread.State.BLOCKED, t.getName() + " blocked on a class-loading lock");
    }

    static Object call(Callable<Object> c) {
        try {
            return c.call();
        } catch (Throwable t) {
            return t instanceof java.lang.reflect.InvocationTargetException ite ? ite.getCause() : t;
        }
    }


    static String describe(Object o) {
        if (o instanceof Throwable t) {
            String d = t.getClass().getName() + ": " + t.getMessage();
            return t.getCause() == null ? d : d + " [cause " + describe(t.getCause()) + "]";
        }
        return o instanceof String str ? "value " + str : "class " + o;
    }

    static void awaitPaused() throws InterruptedException {
        waitFor(() -> WB.aotCustomLoaderRestoreControl(0) == 1, "the paused install");
    }

    static void release() {
        WB.aotCustomLoaderRestoreControl(1);
    }

    static void waitFor(java.util.function.BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timeout waiting for " + what);
            }
            Thread.sleep(10);
        }
    }

    // A definition in the system loader without its class-loading lock (see unlockeddefine).
    static Class<?> defineUnlocked(String api, String name, byte[] b) throws Exception {
        try {
            return switch (api) {
                case "lookup" -> MethodHandles.lookup().defineClass(b);
                case "jni" -> jniDefine(name, SCL, b);
                case "classloader" -> (Class<?>) MethodHandles.privateLookupIn(ClassLoader.class, MethodHandles.lookup())
                    .findVirtual(ClassLoader.class, "defineClass",
                                 MethodType.methodType(Class.class, String.class, byte[].class, int.class, int.class))
                    .invoke(SCL, name, b, 0, b.length);
                default -> throw new IllegalArgumentException(api);
            };
        } catch (Error | Exception e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    static native Class<?> jniDefine(String name, ClassLoader loader, byte[] bytes);

    static byte[] bytes(String resource) throws Exception {
        try (InputStream in = SCL.getResourceAsStream(resource)) {
            return in.readAllBytes();
        }
    }
}
