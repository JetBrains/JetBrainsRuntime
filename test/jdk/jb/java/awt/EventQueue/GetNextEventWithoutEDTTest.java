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
 * @summary JBR-6881: EventQueue must not fail when no event dispatch thread exists:
 *          getNextEvent() on a non-EDT thread blocks until an event is posted
 * @run main/othervm -Djava.awt.headless=true GetNextEventWithoutEDTTest
 * @run main/othervm -Djava.awt.headless=true -ea -esa GetNextEventWithoutEDTTest
 */

import java.awt.AWTEvent;
import java.awt.EventQueue;
import java.awt.event.InvocationEvent;
import java.util.concurrent.atomic.AtomicReference;

public class GetNextEventWithoutEDTTest {
    public static void main(String[] args) throws Exception {
        // A private queue: nothing has been posted to it, so it has no event dispatch thread.
        EventQueue eq = new EventQueue();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<AWTEvent> received = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                received.set(eq.getNextEvent());
            } catch (InterruptedException ignored) {
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "non-EDT reader");
        reader.setDaemon(true);
        reader.start();
        reader.join(2000);
        if (failure.get() != null) {
            throw new RuntimeException("getNextEvent() failed while no EDT exists", failure.get());
        }
        if (!reader.isAlive()) {
            throw new RuntimeException("getNextEvent() returned without an event: " + received.get());
        }
        reader.interrupt();
        reader.join(5000);
        System.out.println("Test PASSED");
    }
}
