/*
 * Copyright (c) 2016, Oracle and/or its affiliates. All rights reserved.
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

import java.awt.AWTEvent;
import java.awt.AWTException;
import java.awt.Dimension;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.KeyboardFocusManager;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.AWTEventListener;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
import java.awt.image.MultiResolutionImage;
import java.awt.image.RenderedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.UIManager.LookAndFeelInfo;
import javax.swing.UnsupportedLookAndFeelException;
import javax.swing.WindowConstants;

/*
 * @test
 * @key headful
 * @bug 8136998
 * @summary Checks that JComboBox does not prevent mouse-wheel scrolling JScrollPane.
 * @library ../../regtesthelpers
 * @build Util
 * @run main bug8136998
 * @author Alexey Ivanov
 */
public class bug8136998 {

    private static final String[] ITEMS = new String[] {
        "A", "B", "C", "D", "E", "F"
    };

    private final Robot robot;

    private JFrame frame;
    private JComboBox comboBox;
    private JScrollPane scrollPane;

    /** Mouse wheel events seen by the toolkit during the current L&F run (diagnostics only). */
    private final List<String> wheelEvents = Collections.synchronizedList(new ArrayList<>());
    private final AWTEventListener wheelRecorder = e -> {
        MouseWheelEvent w = (MouseWheelEvent) e;
        wheelEvents.add(String.format("%d ms: rotation=%.2f, scrollAmount=%d, source=%s",
                System.currentTimeMillis(), w.getPreciseWheelRotation(), w.getScrollAmount(),
                w.getComponent().getClass().getSimpleName()));
    };

    public static void main(String[] args) throws Exception {
        iterateLookAndFeels(new bug8136998());
    }

    protected static void iterateLookAndFeels(final bug8136998 test) throws Exception {
        LookAndFeelInfo[] lafInfo = UIManager.getInstalledLookAndFeels();
        for (LookAndFeelInfo info : lafInfo) {
            try {
                UIManager.setLookAndFeel(info.getClassName());
                System.out.println("Look and Feel: " + info.getClassName());
                test.runTest(info.getName());
            } catch (UnsupportedLookAndFeelException e) {
                System.out.println("Skipping unsupported LaF: " + info);
            }
        }
    }

    public bug8136998() throws AWTException {
        robot = new Robot();
        robot.setAutoDelay(200);
    }

    private void setupUI() {
        frame = new JFrame();
        frame.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);

        comboBox = new JComboBox<>(ITEMS);

        JPanel scrollable = new JPanel();
        scrollable.setLayout(new BoxLayout(scrollable, BoxLayout.Y_AXIS));

        scrollable.add(Box.createVerticalStrut(200));
        scrollable.add(comboBox);
        scrollable.add(Box.createVerticalStrut(200));

        scrollPane = new JScrollPane(scrollable);

        frame.add(scrollPane);

        frame.setSize(100, 200);
        frame.setVisible(true);
    }

    public void runTest(String lafName) throws Exception {
        wheelEvents.clear();
        Toolkit.getDefaultToolkit().addAWTEventListener(wheelRecorder, AWTEvent.MOUSE_WHEEL_EVENT_MASK);
        try {
            SwingUtilities.invokeAndWait(this::setupUI);

            robot.waitForIdle();

            SwingUtilities.invokeAndWait(() ->
                scrollPane.getViewport().scrollRectToVisible(comboBox.getBounds())
            );
            robot.waitForIdle();

            // Move mouse pointer to the center of the combo box
            Point p = comboBox.getLocationOnScreen();
            Dimension d = comboBox.getSize();
            Point target = new Point(p.x + d.width / 2, p.y + d.height / 2);
            robot.mouseMove(target.x, target.y);

            // The currently visible rectangle in scrollPane
            Rectangle viewRect0 = Util.invokeOnEDT(scrollPane.getViewport()::getViewRect);

            // Scroll the scrollPane with mouse wheel
            long wheelTime = System.currentTimeMillis();
            robot.mouseWheel(1);
            robot.waitForIdle();

            // The updated rectangle
            Rectangle viewRect1 = Util.invokeOnEDT(scrollPane.getViewport()::getViewRect);
            long readTime = System.currentTimeMillis();

            if (viewRect0.y == viewRect1.y) {
                dumpDiagnostics(lafName, target, viewRect0, viewRect1, wheelTime, readTime);
                throw new RuntimeException("Mouse wheel should have scrolled the JScrollPane");
            }
        } finally {
            Toolkit.getDefaultToolkit().removeAWTEventListener(wheelRecorder);
            if (frame != null) {
                frame.dispose();
            }
        }

        System.out.println("Test passed");
    }

    /**
     * Prints the window/focus/pointer state and the wheel events seen, and saves screenshots
     * of all screens to the current (scratch) directory, which jtreg -savescratch keeps on failure.
     */
    private void dumpDiagnostics(String lafName, Point target, Rectangle viewRect0, Rectangle viewRect1,
                                 long wheelTime, long readTime) {
        System.out.println("=== Diagnostics for " + lafName + " ===");
        System.out.println("viewRect before wheel: " + viewRect0 + ", after: " + viewRect1);
        System.out.println("pointer target: " + target);
        PointerInfo pi = MouseInfo.getPointerInfo();
        System.out.println("pointer now: " + (pi == null ? "unknown" : pi.getLocation()));
        System.out.println("wheel sent at " + wheelTime + " ms, viewRect read at " + readTime + " ms");
        try {
            SwingUtilities.invokeAndWait(() -> {
                System.out.println("frame bounds: " + frame.getBounds()
                        + ", on screen: " + frame.getLocationOnScreen()
                        + ", showing=" + frame.isShowing()
                        + ", active=" + frame.isActive()
                        + ", focused=" + frame.isFocused());
                System.out.println("focused window: "
                        + KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusedWindow());
                System.out.println("combo on screen: "
                        + new Rectangle(comboBox.getLocationOnScreen(), comboBox.getSize())
                        + ", popup visible=" + comboBox.isPopupVisible());
                System.out.println("vertical scrollbar: value=" + scrollPane.getVerticalScrollBar().getValue()
                        + ", unitIncrement=" + scrollPane.getVerticalScrollBar().getUnitIncrement()
                        + ", wheelScrollingEnabled=" + scrollPane.isWheelScrollingEnabled());
            });
        } catch (Exception e) {
            System.out.println("cannot read component state: " + e);
        }
        // Wait a bit and check whether the wheel event arrives late (timing vs. not delivered at all)
        robot.delay(2000);
        robot.waitForIdle();
        try {
            Rectangle late = Util.invokeOnEDT(scrollPane.getViewport()::getViewRect);
            System.out.println("viewRect 2 s later: " + late);
        } catch (Exception e) {
            System.out.println("cannot read late viewRect: " + e);
        }
        synchronized (wheelEvents) {
            System.out.println("wheel events received: " + wheelEvents.size());
            wheelEvents.forEach(s -> System.out.println("  " + s));
        }

        String base = "bug8136998-" + lafName.replaceAll("[^A-Za-z0-9]", "_");
        GraphicsDevice[] screens = GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices();
        for (int i = 0; i < screens.length; i++) {
            Rectangle bounds = screens[i].getDefaultConfiguration().getBounds();
            File file = new File(base + "-screen" + i + ".png");
            try {
                MultiResolutionImage mri = robot.createMultiResolutionScreenCapture(bounds);
                List<Image> variants = mri.getResolutionVariants();
                // The last variant has the native (device pixel) resolution
                Image img = variants.get(variants.size() - 1);
                ImageIO.write(toRendered(img), "png", file);
                System.out.println("screenshot of screen " + i + " " + bounds + ": " + file.getAbsolutePath());
            } catch (Exception e) {
                System.out.println("cannot save screenshot of screen " + i + ": " + e);
            }
        }
    }

    private static RenderedImage toRendered(Image img) {
        if (img instanceof RenderedImage) {
            return (RenderedImage) img;
        }
        BufferedImage bi = new BufferedImage(img.getWidth(null), img.getHeight(null), BufferedImage.TYPE_INT_RGB);
        bi.getGraphics().drawImage(img, 0, 0, null);
        return bi;
    }
}
