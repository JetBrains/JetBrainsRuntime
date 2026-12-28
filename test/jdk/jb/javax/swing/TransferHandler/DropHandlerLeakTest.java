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

import java.awt.Point;
import java.awt.dnd.DnDConstants;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetDragEvent;
import java.awt.dnd.DropTargetDropEvent;
import java.awt.dnd.DropTargetEvent;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.TransferHandler;

/*
 * @test
 * @summary JBR-11009 verifies that the shared Swing DropHandler does not retain the last drop target component
 * @key headful
 * @run main/othervm DropHandlerLeakTest
 */
public class DropHandlerLeakTest {
  private static final int GC_ATTEMPTS = 50;
  private static final int GC_DELAY_MS = 50;

  public static void main(String[] args) throws Exception {
    if (isRetained(true, target -> {})) {
      throw new RuntimeException("Test error: the component is retained without a drag");
    }

    List<String> failures = new ArrayList<>();
    check("drag over and exit, import accepted", true, DropHandlerLeakTest::dragAndExit, failures);
    check("drag over and exit, import rejected", false, DropHandlerLeakTest::dragAndExit, failures);
    check("drop accepted", true, DropHandlerLeakTest::dragAndDrop, failures);
    check("drop rejected", false, DropHandlerLeakTest::dragAndDrop, failures);

    if (!failures.isEmpty()) {
      throw new RuntimeException("The drop target component is retained after: " + failures);
    }
  }

  private static void check(
      String name,
      boolean canImport,
      Consumer<DropTarget> drag,
      List<String> failures
  ) throws Exception {
    boolean retained = isRetained(canImport, drag);
    System.out.println((retained ? "FAILED: " : "passed: ") + name);
    if (retained) {
      failures.add(name);
    }
  }

  private static boolean isRetained(boolean canImport, Consumer<DropTarget> drag) throws Exception {
    List<WeakReference<JPanel>> result = new ArrayList<>();
    SwingUtilities.invokeAndWait(() -> {
      JPanel panel = new JPanel();
      panel.setSize(100, 100);
      panel.setTransferHandler(new TestTransferHandler(canImport));
      drag.accept(panel.getDropTarget());
      result.add(new WeakReference<>(panel));
    });

    WeakReference<JPanel> reference = result.getFirst();
    for (int i = 0; i < GC_ATTEMPTS && reference.get() != null; i++) {
      System.gc();
      Thread.sleep(GC_DELAY_MS);
    }
    return reference.get() != null;
  }

  private static void dragAndExit(DropTarget target) {
    target.dragEnter(dragEvent(target));
    target.dragOver(dragEvent(target));
    target.dragExit(new DropTargetEvent(target.getDropTargetContext()));
  }

  private static void dragAndDrop(DropTarget target) {
    target.dragEnter(dragEvent(target));
    target.dragOver(dragEvent(target));
    target.drop(new DropTargetDropEvent(target.getDropTargetContext(), new Point(10, 10),
        DnDConstants.ACTION_COPY, DnDConstants.ACTION_COPY));
  }

  private static DropTargetDragEvent dragEvent(DropTarget target) {
    return new DropTargetDragEvent(target.getDropTargetContext(), new Point(10, 10),
        DnDConstants.ACTION_COPY, DnDConstants.ACTION_COPY);
  }

  private static class TestTransferHandler extends TransferHandler {
    private final boolean canImport;

    TestTransferHandler(boolean canImport) {
      this.canImport = canImport;
    }

    @Override
    public boolean canImport(TransferSupport support) {
      return canImport;
    }

    @Override
    public boolean importData(TransferSupport support) {
      return true;
    }
  }
}
