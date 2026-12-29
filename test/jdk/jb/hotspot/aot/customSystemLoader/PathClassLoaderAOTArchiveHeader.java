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
 * @summary Check the AOT archive header flag for custom system loader classes.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbootclasspath/a:WhiteBox.jar PathClassLoaderAOTArchiveHeader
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
import jdk.test.whitebox.WhiteBox;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTArchiveHeader {
    static final String LOADER = "com.intellij.util.lang.PathClassLoader";
    static final WhiteBox WB = WhiteBox.getWhiteBox();
    static final int VERSION = WB.getCurrentCDSVersion();
    static final Pattern CUSTOM_LOADER_FLAG = Pattern.compile("- has_custom_system_loader_classes: +(\\d+)");
    static final Pattern HEADER_VERSION = Pattern.compile("- version: +0x([0-9a-f]+)");
    static int flagOffset;
    static int versionOffset;
    static String classPath;

    public static void main(String[] args) throws Exception {
        flagOffset = WB.getCDSOffsetForName("FileMapHeader::_has_custom_system_loader_classes");
        versionOffset = WB.getCDSOffsetForName("GenericCDSFileMapHeader::_version");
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

        System.out.println("CASE: archive with custom system loader classes");
        Header system = createCache("system", true, List.of());
        check(system.flag == 1 && system.version == VERSION, "custom system loader header " + system);
        replay(system.cache, "on", true, List.of()).shouldHaveExitValue(0)
            .shouldContain("Bound 5 AOT-linked class(es) in the custom system class loader")
            .shouldContain("APP_COMPLETED");

        System.out.println("CASE: builtin-only archive");
        Header builtin = createCache("builtin", false, List.of());
        check(builtin.flag == 0, "builtin-only header " + builtin);
        replay(builtin.cache, "on", false, List.of()).shouldHaveExitValue(0)
            .shouldContain("Using AOT-linked classes: true")
            .shouldNotContain("AOT-linked class(es) in the custom system class loader")
            .shouldContain("APP_COMPLETED");

        System.out.println("CASE: loader registration declined during training");
        Header none = createCache("none", true, List.of("-Didea.aot.class.loader.registration=false"));
        check(none.flag == 0, "header without custom system loader classes " + none);
        replay(none.cache, "on", true, List.of()).shouldHaveExitValue(0)
            .shouldContain("Using AOT-linked classes: true")
            .shouldNotContain("AOT-linked class(es) in the custom system class loader")
            .shouldNotContain("to register, but it did not")
            .shouldContain("APP_COMPLETED");

        String unlisted = patch(system, "unlisted", flagOffset, new byte[] {0});
        String phantom = patch(builtin, "phantom", flagOffset, new byte[] {1});
        for (String mode : List.of("on", "auto")) {
            System.out.println("CASE: archived classes with a cleared header flag, AOTMode=" + mode);
            checkInconsistent(replay(unlisted, mode, true, List.of()));

            System.out.println("CASE: header flag set without archived classes, AOTMode=" + mode);
            checkInconsistent(replay(phantom, mode, true, List.of()));
        }

        byte[] previousVersion = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.nativeOrder())
                                           .putInt(VERSION - 1).array();
        String old = patch(system, "version-previous", versionOffset, previousVersion);
        for (String mode : List.of("on", "auto")) {
            System.out.println("CASE: archive version " + (VERSION - 1) + ", AOTMode=" + mode);
            OutputAnalyzer out = replay(old, mode, true, List.of());
            checkRejected(out, mode, "version 0x" + Integer.toHexString(VERSION - 1)
                                     + " does not match the required version 0x" + Integer.toHexString(VERSION));
        }
    }

    record Header(String cache, int flag, int version) {}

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
        Matcher flag = CUSTOM_LOADER_FLAG.matcher(header);
        Matcher version = HEADER_VERSION.matcher(header);
        check(flag.find() && version.find(), "header fields in " + map);

        Header h = new Header(cache, Integer.parseInt(flag.group(1)), Integer.parseInt(version.group(1), 16));
        try (RandomAccessFile f = new RandomAccessFile(cache, "r")) {
            f.seek(flagOffset);
            check(f.readUnsignedByte() == h.flag, "custom system loader flag in " + cache);
            byte[] b = new byte[Integer.BYTES];
            f.seek(versionOffset);
            f.readFully(b);
            check(ByteBuffer.wrap(b).order(ByteOrder.nativeOrder()).getInt() == h.version, "archive version in " + cache);
        }
        return h;
    }

    static String patch(Header h, String name, int offset, byte[] value) throws Exception {
        Path copy = Path.of(name + ".aot").toAbsolutePath();
        Files.copy(Path.of(h.cache), copy, StandardCopyOption.REPLACE_EXISTING);
        try (RandomAccessFile f = new RandomAccessFile(copy.toFile(), "rw")) {
            f.seek(offset);
            f.write(value);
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
    static void checkInconsistent(OutputAnalyzer out) {
        out.shouldHaveExitValue(1)
           .shouldContain("The AOT cache is inconsistent: header and class table disagree on custom system loader classes")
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
