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
 * @test
 * @summary JBR-10795: archived heap objects that can be split or skipped must
 *          stay within 256 KiB, so that the archived heap keeps the default
 *          alignment and can be used by Shenandoah with small regions.
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @run main/othervm/timeout=300 OptionalLargeHeapObjects
 */

import java.io.PrintWriter;

import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class OptionalLargeHeapObjects {
    // A single-level table of this many strings is larger than 256 KiB, but smaller than 1 MiB.
    // It must be split into smaller arrays.
    static final int NUM_STRINGS = 100_000;
    // Integer$IntegerCache.archivedCache is then a ~400 KiB array. It is a sub-graph root,
    // so it must be skipped.
    static final String AUTOBOX_CACHE_MAX = "-XX:AutoBoxCacheMax=100000";

    static final String CONFIG = "OptionalLargeHeapObjects.txt";
    static final String ARCHIVE = "OptionalLargeHeapObjects.jsa";

    public static void main(String[] args) throws Exception {
        try (PrintWriter out = new PrintWriter(CONFIG)) {
            out.println("VERSION: 1.0");
            out.println("@SECTION: String");
            for (int i = 0; i < NUM_STRINGS; i++) {
                String s = "optional_large_heap_objects_" + i;
                out.println(s.length() + ": " + s);
            }
        }

        run("-XX:+UseG1GC", AUTOBOX_CACHE_MAX, "-Xshare:dump", "-XX:SharedArchiveFile=" + ARCHIVE,
            "-XX:SharedArchiveConfigFile=" + CONFIG, "-Xlog:aot", "-Xlog:aot+heap")
            .shouldHaveExitValue(0)
            .shouldContain("string table array (primary)")
            .shouldContain("Cannot archive the sub-graph referenced from [Ljava.lang.Integer;")
            .shouldContain("Heap region alignment is 262144 bytes");

        // Shenandoah regions are smaller than 1 MiB with this heap size.
        OutputAnalyzer out = run("-XX:+UseShenandoahGC", "-Xmx1g", AUTOBOX_CACHE_MAX, "-Xshare:auto",
                                 "-XX:SharedArchiveFile=" + ARCHIVE, "-Xlog:aot", "-Xlog:aot+heap",
                                 "-version");
        if (out.getExitValue() != 0 && out.getOutput().matches("(?s).*(Unrecognized VM option|not supported in this VM).*")) {
            System.out.println("Skipped, Shenandoah is not available");
            return;
        }
        out.shouldHaveExitValue(0)
           .shouldMatch("Heap data mapped at|Loaded heap");
    }

    static OutputAnalyzer run(String... vmArgs) throws Exception {
        return ProcessTools.executeProcess(ProcessTools.createLimitedTestJavaProcessBuilder(vmArgs));
    }
}
