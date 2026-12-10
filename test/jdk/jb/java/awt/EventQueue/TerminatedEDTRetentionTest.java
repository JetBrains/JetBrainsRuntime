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
 * @summary JBR-10905: verifies that event dispatch threads stopped by AWTAutoShutdown
 *          become unreachable (sun.awt.AWTThreading must not retain them)
 * @run main/othervm -Djava.awt.headless=true TerminatedEDTRetentionTest
 */

import java.awt.EventQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

public class TerminatedEDTRetentionTest {
    private static final int RESTARTS = 5;

    public static void main(String[] args) throws Exception {
        List<WeakReference<Thread>> edts = new ArrayList<>();
        for (int i = 0; i < RESTARTS; i++) {
            EventQueue.invokeAndWait(() -> edts.add(new WeakReference<>(Thread.currentThread())));
            // AWTAutoShutdown stops an idle EDT after SAFETY_TIMEOUT (1 s) when there are no peers
            waitUntilTerminated(edts.get(edts.size() - 1));
        }
        for (int i = 0; i < edts.size(); i++) {
            for (int j = 0; j < i; j++) {
                if (edts.get(i).get() == edts.get(j).get()) {
                    throw new RuntimeException("The EDT was not restarted; the test assumption does not hold");
                }
            }
        }

        long deadline = System.currentTimeMillis() + 10_000;
        int retained;
        do {
            System.gc();
            Thread.sleep(100);
            retained = (int) edts.stream().filter(r -> r.get() != null).count();
        } while (retained > 0 && System.currentTimeMillis() < deadline);

        System.out.println("EDT restarts: " + RESTARTS + ", terminated EDTs still reachable after GC: " + retained);
        if (retained > 0) {
            throw new RuntimeException(retained + " of " + RESTARTS + " terminated EDTs are still reachable");
        }
    }

    private static void waitUntilTerminated(WeakReference<Thread> ref) throws InterruptedException {
        Thread t = ref.get();
        if (t != null) {
            t.join(10_000);
            if (t.isAlive()) {
                throw new RuntimeException("EDT " + t.getName() + " did not stop within 10 s");
            }
        }
    }
}
