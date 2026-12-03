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
 * @summary Regression test for JBR-10880 Component leakage after AncestorListener usage
 * @library /javax/swing/regtesthelpers
 * @build Util
 * @run main/othervm -Xmx8m MemLeak
 */

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.event.AncestorEvent;
import javax.swing.event.AncestorListener;

public class MemLeak {
    public static void main(String[] args) throws Exception {
        var result = new CompletableFuture<Boolean>();

        SwingUtilities.invokeLater(() -> {
            var permanentPanel = new JPanel();

            var temporaryPanel = new JPanel();
            var ancestorListener = new AncestorListener() {
                @Override public void ancestorAdded(AncestorEvent event) {}
                @Override public void ancestorRemoved(AncestorEvent event) {}
                @Override public void ancestorMoved(AncestorEvent event) {}
            };
            temporaryPanel.addAncestorListener(ancestorListener);

            permanentPanel.add(temporaryPanel);

            var temporaryPanelRef = new WeakReference<JPanel>(temporaryPanel);

            SwingUtilities.invokeLater(() -> {
                temporaryPanel.setVisible(false);
                SwingUtilities.invokeLater(() -> {
                    temporaryPanel.setVisible(true);
                    SwingUtilities.invokeLater(() -> {
                        permanentPanel.remove(temporaryPanel);
                        temporaryPanel.removeAncestorListener(ancestorListener);
                        SwingUtilities.invokeLater(() -> {
                            Util.generateOOME();
                            result.complete(temporaryPanelRef.get() == null);
                            Reference.reachabilityFence(permanentPanel);
                        });
                    });
                });
            });
        });

        if (!result.get(5, TimeUnit.SECONDS)) {
            throw new RuntimeException("Component is leaked after usage of ancestor listener");
        }
    }
}
