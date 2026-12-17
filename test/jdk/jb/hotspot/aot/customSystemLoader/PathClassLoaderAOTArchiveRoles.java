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
 * @summary Reject an AOT cache whose loader-role mask disagrees with its archived class sets.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @run main/othervm/timeout=600 PathClassLoaderAOTArchiveRoles
 */

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTArchiveRoles {
    static final String LOADER = "com.intellij.util.lang.PathClassLoader";
    static final int VERSION = 22;            // CURRENT_CDS_ARCHIVE_VERSION
    static final int VERSION_OFFSET = 8;      // GenericCDSFileMapHeader: _magic, _crc, _version
    static final Pattern ROLES = Pattern.compile("- aot_linked_loader_roles: +0x([0-9a-f]+)");
    static final Pattern ROLES_OFFSET = Pattern.compile("- aot_linked_loader_roles_offset: +(\\d+)");
    static final Pattern HEADER_VERSION = Pattern.compile("- version: +0x([0-9a-f]+)");
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "package-app");
        if (!CompilerUtils.compile(src, Path.of("roles-classes"), "-cp", pclJar.toString())) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("roles-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, Path.of("roles-classes"));
        classPath = pclJar + File.pathSeparator + appJar;

        System.out.println("CASE: SYSTEM set: role mask 0x1, archive version " + VERSION);
        Header system = createCache("system", true, List.of());
        check(system.roles == 0x1 && system.version == VERSION, "SYSTEM header " + system);
        replay(system.cache, "on", true, List.of()).shouldHaveExitValue(0)
            .shouldContain("Bound 5 AOT-linked class(es) in the custom system class loader")
            .shouldContain("APP_COMPLETED");

        System.out.println("CASE: builtin-only archive (AOTLinkCustomSystemLoaderClasses off in all phases): role mask 0x0");
        Header builtin = createCache("builtin", false, List.of());
        check(builtin.roles == 0x0, "builtin-only header " + builtin);
        replay(builtin.cache, "on", false, List.of()).shouldHaveExitValue(0)
            .shouldContain("Using AOT-linked classes: true")
            .shouldNotContain("AOT-linked class(es) in the custom system class loader")
            .shouldContain("APP_COMPLETED");

        System.out.println("CASE: no SYSTEM set (the loader refused the binding in training): role mask 0x0");
        Header none = createCache("none", true, List.of("-Didea.aot.class.loader.registration=false"));
        check(none.roles == 0x0, "header without a SYSTEM set " + none);
        replay(none.cache, "on", true, List.of()).shouldHaveExitValue(0)
            .shouldContain("Using AOT-linked classes: true")
            .shouldNotContain("AOT-linked class(es) in the custom system class loader")
            .shouldNotContain("to register, but it did not")
            .shouldContain("APP_COMPLETED");

        for (int mask : new int[] {0x3, 0x2, 0x80000001}) {
            String m = Integer.toHexString(mask);
            String patched = patch(system, "roles-" + m, system.rolesOffset, mask);
            for (String mode : new String[] {"on", "auto"}) {
                System.out.println("CASE: unknown role bits 0x" + m + ", AOTMode=" + mode);
                checkRejected(replay(patched, mode, true, List.of()), mode,
                    "has AOT-linked classes for unknown loader roles (role mask 0x" + m + ", known 0x1)");
            }
        }

        // Header and class table disagree: the whole cache is rejected (VM exit in on and auto).
        String unlisted = patch(system, "unlisted", system.rolesOffset, 0x0);
        String phantom = patch(builtin, "phantom", builtin.rolesOffset, 0x1);
        for (String mode : new String[] {"on", "auto"}) {
            System.out.println("CASE: SYSTEM set not listed in the header (mask 0x0), AOTMode=" + mode);
            checkInconsistent(replay(unlisted, mode, true, List.of()), mode,
                              "its header lists loader roles 0x0, its class table has 0x1");
            System.out.println("CASE: SYSTEM role listed without a set (mask 0x1), AOTMode=" + mode);
            checkInconsistent(replay(phantom, mode, true, List.of()), mode,
                              "its header lists loader roles 0x1, its class table has 0x0");
        }

        String old = patch(system, "version-previous", VERSION_OFFSET, VERSION - 1);
        for (String mode : new String[] {"on", "auto"}) {
            System.out.println("CASE: archive version " + (VERSION - 1) + ", AOTMode=" + mode);
            OutputAnalyzer out = replay(old, mode, true, List.of());
            checkRejected(out, mode, "version 0x" + Integer.toHexString(VERSION - 1)
                                     + " does not match the required version 0x" + Integer.toHexString(VERSION));
            out.shouldNotContain("unknown loader roles");
        }
    }

    record Header(String cache, int roles, int rolesOffset, int version) {}

    static Header createCache(String name, boolean linkFlag, List<String> extra) throws Exception {
        String config = name + ".aotconfig";
        String cache = Path.of(name + ".aot").toAbsolutePath().toString();
        List<String> training = new ArrayList<>(extra);
        training.addAll(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=" + config, "poc.pkg.a.Main"));
        java(linkFlag, training).shouldHaveExitValue(0).shouldContain("APP_COMPLETED");
        String map = name + "-map.log";
        List<String> assembly = new ArrayList<>(extra);
        assembly.addAll(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=" + config, "-XX:AOTCache=" + cache,
                                "-Xlog:aot+map=info:file=" + map));
        java(linkFlag, assembly).shouldHaveExitValue(0);
        String header = Files.readString(Path.of(map));
        Matcher r = ROLES.matcher(header);
        Matcher o = ROLES_OFFSET.matcher(header);
        Matcher v = HEADER_VERSION.matcher(header);
        check(r.find() && o.find() && v.find(), "header fields in " + map);
        Header h = new Header(cache, Integer.parseUnsignedInt(r.group(1), 16), Integer.parseInt(o.group(1)),
                              Integer.parseInt(v.group(1), 16));
        // The printed offsets are offsets in the in-memory header; they are file offsets only if the header starts
        // the file. Check the file holds the printed values there before any field is patched.
        check(readInt(cache, h.rolesOffset) == h.roles, "loader roles at file offset " + h.rolesOffset + " of " + h);
        check(readInt(cache, VERSION_OFFSET) == h.version, "version at file offset " + VERSION_OFFSET + " of " + h);
        return h;
    }

    static int readInt(String cache, int offset) throws Exception {
        try (RandomAccessFile f = new RandomAccessFile(cache, "r")) {
            byte[] b = new byte[4];
            f.seek(offset);
            f.readFully(b);
            return ByteBuffer.wrap(b).order(ByteOrder.nativeOrder()).getInt();
        }
    }

    // A copy of the cache with a 4-byte header field replaced (header CRC is not verified by default).
    static String patch(Header h, String name, int offset, int value) throws Exception {
        Path copy = Path.of(name + ".aot").toAbsolutePath();
        Files.copy(Path.of(h.cache), copy, StandardCopyOption.REPLACE_EXISTING);
        try (RandomAccessFile f = new RandomAccessFile(copy.toFile(), "rw")) {
            byte[] b = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(value).array();
            f.seek(offset);
            f.write(b);
        }
        return copy.toString();
    }

    // The cache is rejected for this reason only: on exits before main, auto runs without the cache.
    static void checkRejected(OutputAnalyzer out, String mode, String reason) {
        out.shouldContain(reason)
           .shouldNotContain("AOT-linked class(es) in the custom system class loader")
           .shouldNotContain("A fatal error has been detected");
        if (mode.equals("on")) {
            out.shouldHaveExitValue(1).shouldNotContain("SYSTEM_LOADER=");
        } else {
            out.shouldHaveExitValue(0)
               .shouldNotContain("Using AOT-linked classes: true")
               .shouldContain("PRELOADED_BEFORE_USE A1=false B1=false Top=false")
               .shouldContain("APP_COMPLETED");
        }
    }

    // Detected after the archive is mapped: the whole cache is rejected through the unrecoverable loading
    // error path, so the VM exits before main in AOTMode=on and auto alike.
    static void checkInconsistent(OutputAnalyzer out, String mode, String detail) {
        out.shouldHaveExitValue(1)
           .shouldContain("The AOT cache is inconsistent: " + detail)
           .shouldContain("Unable to use AOT cache.")
           .shouldNotContain("AOT-linked class(es) in the custom system class loader")
           .shouldNotContain("SYSTEM_LOADER=")
           .shouldNotContain("A fatal error has been detected");
    }

    static OutputAnalyzer replay(String cache, String mode, boolean linkFlag, List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(extra);
        options.addAll(List.of("-XX:AOTMode=" + mode, "-XX:AOTCache=" + cache, "-XX:-VerifySharedSpaces",
                               "-Xlog:aot=info", "poc.pkg.a.Main"));
        return java(linkFlag, options);
    }

    static OutputAnalyzer java(boolean linkFlag, List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+AOTAllowCustomSystemClassLoader",
            "-XX:" + (linkFlag ? "+" : "-") + "AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=" + LOADER,
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)));
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new RuntimeException("Unexpected: " + what);
        }
    }
}
