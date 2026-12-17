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
 */

import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.awt.Frame;

/*
 * @test
 * bug JBR-10885
 * @summary adding or reordering a lightweight component in a displayable container must not
 *          scan its siblings to find the native peer above it: the peer of a lightweight
 *          component ignores setZOrder(), and the scan makes adding N components O(N^2)
 * @key headful
 * @run main LightweightZOrderScanTest
 */
public class LightweightZOrderScanTest {
    private static final int SIBLINGS = 2000;

    private static volatile boolean counting;
    private static int siblingChecks;
    private static final StringBuilder failures = new StringBuilder();

    /** A lightweight component that counts how often z-order code asks its siblings about themselves. */
    static class Sibling extends Component {
        @Override
        public boolean isDisplayable() {
            if (counting) siblingChecks++;
            return super.isDisplayable();
        }

        @Override
        public boolean isLightweight() {
            if (counting) siblingChecks++;
            return super.isLightweight();
        }
    }

    public static void main(String[] args) throws Exception {
        EventQueue.invokeAndWait(LightweightZOrderScanTest::test);
        if (failures.length() > 0) {
            throw new RuntimeException("the z-order update of a lightweight component scans its siblings:"
                    + failures);
        }
    }

    private static void test() {
        Frame frame = new Frame("LightweightZOrderScanTest");
        try {
            Container container = new Container(); // lightweight
            for (int i = 0; i < SIBLINGS; i++) {
                container.add(new Sibling());
            }
            frame.add(container);
            frame.addNotify(); // creates the peers; the frame is never shown

            // The lowest index is the top of the z-order, and the scan for the native peer above
            // walks from the index above the component down to 0. So the probe must stay at the
            // highest index (the bottom) for the scan to visit every sibling; at index 0 there is
            // nothing above it and the checks below would pass even without the fix.
            Component probe = new Component() {};
            check("add() at the bottom of the z-order", () -> container.add(probe));
            if (!probe.isDisplayable() || !probe.isLightweight()) {
                throw new RuntimeException("test setup: the probe must be displayable and lightweight");
            }
            check("setComponentZOrder() to the top and back to the bottom", () -> {
                container.setComponentZOrder(probe, 0);
                container.setComponentZOrder(probe, container.getComponentCount() - 1);
            });
        } finally {
            frame.dispose();
        }
    }

    private static void check(String what, Runnable action) {
        siblingChecks = 0;
        counting = true;
        try {
            action.run();
        } finally {
            counting = false;
        }
        System.out.println(what + ": " + siblingChecks + " sibling checks for " + SIBLINGS + " siblings");
        // A scan for the heavyweight peer above asks every sibling above the component
        // isDisplayable() and isLightweight(), i.e. 2 * SIBLINGS checks.
        if (siblingChecks >= SIBLINGS / 2) {
            failures.append("\n  ").append(what).append(": ").append(siblingChecks).append(" sibling checks");
        }
    }
}
