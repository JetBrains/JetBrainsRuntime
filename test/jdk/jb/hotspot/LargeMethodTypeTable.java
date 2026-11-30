/*
 * Copyright 2026 JetBrains s.r.o.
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
 */

/*
 * @test id=default
 * @summary JBR-10795: AOT cache must be created when MethodType.internTable
 *          grows beyond 256 KiB, and must be usable by all collectors whose
 *          region size permits it.
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build LargeMethodTypeTable
 * @run main/othervm/timeout=900 LargeMethodTypeTable
 */

/*
 * @test id=compact-headers
 * @summary JBR-10795: same as above, with compact object headers.
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build LargeMethodTypeTable
 * @run main/othervm/timeout=900 LargeMethodTypeTable -XX:+UseCompactObjectHeaders
 */

/*
 * @test id=no-coops
 * @summary JBR-10795: same as above, without compressed oops.
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build LargeMethodTypeTable
 * @run main/othervm/timeout=900 LargeMethodTypeTable -XX:-UseCompressedOops
 */

import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import jdk.test.lib.cds.SimpleCDSAppTester;
import jdk.test.lib.compiler.InMemoryJavaCompiler;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class LargeMethodTypeTable {
    // Each lambda below has a unique captured-argument signature, which yields
    // ~3 unique MethodTypes. ConcurrentHashMap grows its table to 65536
    // entries (65536 * 4 + 16 = 262160 bytes > 256 KiB) after 24576 entries.
    // Don't increase it: the next table size (131072 entries) is larger than
    // 1 MiB without compressed oops. If the table gets smaller, the assembly
    // checker fails instead of passing silently.
    static final int NUM_LAMBDAS = 15000;
    static final int PER_CLASS = 1000;
    static final String[] TYPES = {
        "String", "Integer", "Long", "Short", "Byte", "Double",
        "Float", "Character", "Boolean", "Object", "Number", "StringBuilder"
    };

    static final String APP_DONE = "LMTTApp done";
    static final String HEAP_USED = "Heap data mapped at|Loaded heap";
    static final String ALIGNMENT = "1048576 bytes";

    static String aotCache;
    static String[] commonVmArgs;

    // args: VM options used for both creating and using the AOT cache.
    public static void main(String[] args) throws Exception {
        commonVmArgs = args;
        writeAppJar();

        SimpleCDSAppTester tester = SimpleCDSAppTester.of("LargeMethodTypeTable")
            .classpath("app.jar")
            .appCommandLine("LMTTApp")
            .addVmArgs(commonVmArgs)
            .addVmArgs("-Xlog:aot+heap=info")
            .setAssemblyChecker((OutputAnalyzer out) -> {
                    out.shouldNotContain("Cannot archive the sub-graph");
                    out.shouldContain("Heap region alignment increased to " + ALIGNMENT);
                })
            .setProductionChecker((OutputAnalyzer out) -> {
                    out.shouldContain(APP_DONE);
                })
            .runAOTWorkflow();
        aotCache = tester.aotCacheFile();

        // G1 regions are never smaller than 1M; the archived heap is mapped at a region
        // boundary near the end of the heap.
        production(true, "-XX:+UseG1GC", "-Xmx128m");
        production(true, "-XX:+UseG1GC", "-Xmx16g");
        production(true, "-XX:+UseG1GC", "-Xmx4g", "-XX:G1HeapRegionSize=32m");

        // These collectors load the archived heap as a whole.
        production(true, "-XX:+UseSerialGC", "-Xmx4g");
        production(true, "-XX:+UseParallelGC", "-Xmx4g");
        production(true, "-XX:+UnlockExperimentalVMOptions", "-XX:+UseEpsilonGC", "-Xmx1g");

        // Shenandoah requires the region size to be at least the alignment of the archived heap.
        production(true, "-XX:+UseShenandoahGC", "-Xmx4g");
        production(true, "-XX:+UseShenandoahGC", "-Xmx4g",
                   "-XX:+UnlockExperimentalVMOptions", "-XX:ShenandoahRegionSize=1m");
        production(false, "-XX:+UseShenandoahGC", "-Xmx4g",
                   "-XX:+UnlockExperimentalVMOptions", "-XX:ShenandoahRegionSize=512k");
        production(false, "-XX:+UseShenandoahGC", "-Xmx256m");
    }

    static void production(boolean heapUsed, String... vmArgs) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(commonVmArgs));
        cmd.addAll(List.of(vmArgs));
        cmd.addAll(List.of("-XX:AOTCache=" + aotCache, "-Xlog:aot", "-Xlog:aot+heap",
                           "-cp", "app.jar", "LMTTApp"));
        OutputAnalyzer out = ProcessTools.executeProcess(
            ProcessTools.createLimitedTestJavaProcessBuilder(cmd));
        if (out.getExitValue() != 0 && out.getOutput().matches("(?s).*(Unrecognized VM option|not supported in this VM).*")) {
            System.out.println("Skipped, collector is not available: " + cmd);
            return;
        }
        out.shouldHaveExitValue(0);
        out.shouldContain(APP_DONE);
        if (heapUsed) {
            out.shouldMatch(HEAP_USED);
        } else {
            out.shouldContain("require a GC region size of at least " + ALIGNMENT);
            out.shouldNotMatch(HEAP_USED);
        }
    }

    static void writeAppJar() throws Exception {
        Map<String, String> sources = new HashMap<>();
        int numClasses = (NUM_LAMBDAS + PER_CLASS - 1) / PER_CLASS;
        StringBuilder app = new StringBuilder("public class LMTTApp {\n")
            .append("  public static void main(String[] a) {\n");
        for (int c = 0; c < numClasses; c++) {
            String name = "LMTTGen" + c;
            app.append("    ").append(name).append(".run();\n");
            StringBuilder sb = new StringBuilder("class ").append(name).append(" {\n")
                .append("  static int count;\n")
                .append("  static void sink(Object... o) { count++; }\n");
            StringBuilder run = new StringBuilder("  static void run() {\n");
            for (int i = c * PER_CLASS; i < Math.min(NUM_LAMBDAS, (c + 1) * PER_CLASS); i++) {
                String[] t = new String[4];
                for (int k = 0, n = i; k < 4; k++, n /= TYPES.length) {
                    t[k] = TYPES[n % TYPES.length];
                }
                sb.append("  static Runnable m").append(i).append("(")
                  .append(t[0]).append(" a, ").append(t[1]).append(" b, ")
                  .append(t[2]).append(" c, ").append(t[3]).append(" d) { return () -> sink(a, b, c, d); }\n");
                run.append("    m").append(i).append("(null, null, null, null).run();\n");
            }
            sb.append(run).append("  }\n}\n");
            sources.put(name, sb.toString());
        }
        app.append("    System.out.println(\"" + APP_DONE + "\");\n  }\n}\n");
        sources.put("LMTTApp", app.toString());

        Map<String, byte[]> classes = InMemoryJavaCompiler.compile(sources);
        try (JarOutputStream jar = new JarOutputStream(new FileOutputStream("app.jar"))) {
            for (Map.Entry<String, byte[]> e : classes.entrySet()) {
                jar.putNextEntry(new JarEntry(e.getKey().replace('.', '/') + ".class"));
                jar.write(e.getValue());
                jar.closeEntry();
            }
        }
    }
}
