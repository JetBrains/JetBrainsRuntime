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

import java.awt.Color;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.font.FontRenderContext;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

import jtreg.SkippedException;

/*
 * @test
 * @summary JBR-10882 Windows: text drawn after the LCD-to-grayscale fallback (non-rectangular clip, translucent
 *          color) must keep the advances of the requested LCD strike, which getFontRenderContext() reports
 * @requires os.family == "windows"
 * @key headful
 * @library /test/lib
 * @run main/othervm LcdFallbackAdvanceTest
 */

/*
 * On Windows, LCD text in a font installed in Windows goes through a GDI strike at the truncated
 * pixel size (FileFontStrike: intPtSize = (int) pts). With fractional metrics off, that strike keeps
 * GDI's integer advances (JBR-1245). When SunGraphics2D.checkFontInfo cannot render LCD text
 * (SurfaceData.canRenderLCDText: clip not rectangular, or the composite not equivalent to Src), it
 * falls back to a grayscale strike with FreeType advances at the exact size. getFontRenderContext()
 * still reports LCD, so layout measured with it and the drawn text disagree.
 *
 * The test draws the same string into an opaque image with LCD antialiasing:
 *   - with a rectangular clip and an opaque color (LCD path),
 *   - with a rounded clip (fallback),
 *   - with a translucent color (fallback),
 * and requires the last ink column to be the same in all three, within TOLERANCE pixels.
 * Only (font, scale) pairs where the LCD and grayscale advances really differ can detect the bug.
 * If no such pair exists on the machine, the test is skipped.
 */
public class LcdFallbackAdvanceTest {
    private static final String TEXT = "MitarbeiterUnterschrift";
    private static final String[] FAMILIES = {"Consolas", "Courier New", "Arial", "Segoe UI", "Tahoma"};
    private static final int SIZE = 13;
    // 13 pt * scale gives a fractional pixel size, so the GDI strike (truncated size) and the FreeType
    // strike (exact size) differ.
    private static final double[] SCALES = {1.25, 1.5, 1.75};
    private static final int WIDTH = 1000, HEIGHT = 120;
    // Glyph images of the two strikes may differ by a pixel at the end of the text; the bug shifts it by
    // about one pixel per glyph.
    private static final int TOLERANCE = 2;

    public static void main(String[] args) {
        if (GraphicsEnvironment.isHeadless()) {
            throw new SkippedException("the GDI strike is not used in headless mode");
        }
        List<String> failures = new ArrayList<>();
        int sensitive = 0;
        for (String family : FAMILIES) {
            Font font = new Font(family, Font.PLAIN, SIZE);
            if (!font.getFamily().equalsIgnoreCase(family)) {
                System.out.println(family + ": not installed, skipped");
                continue;
            }
            for (double scale : SCALES) {
                String id = String.format("%s %d pt, scale %.2f", family, SIZE, scale);
                FontRenderContext lcd = newGraphics(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), font, scale)
                        .getFontRenderContext();
                FontRenderContext gray = new FontRenderContext(lcd.getTransform(),
                        RenderingHints.VALUE_TEXT_ANTIALIAS_ON, RenderingHints.VALUE_FRACTIONALMETRICS_OFF);
                double lcdAdvance = advance(font, lcd), grayAdvance = advance(font, gray);
                if (lcdAdvance == grayAdvance) {
                    System.out.printf("%s: LCD and grayscale advances are equal (%.2f), not sensitive%n",
                            id, lcdAdvance);
                    continue;
                }
                sensitive++;
                int rect = endColumn(font, scale, new Rectangle(0, 0, WIDTH, HEIGHT), Color.BLACK);
                int round = endColumn(font, scale,
                        new RoundRectangle2D.Double(0, 0, WIDTH / scale, HEIGHT / scale, 12, 12), Color.BLACK);
                int translucent = endColumn(font, scale, new Rectangle(0, 0, WIDTH, HEIGHT), new Color(0, 0, 0, 128));
                String line = String.format("%s: advance LCD %.2f / grayscale %.2f; last ink column: "
                        + "rectangular clip %d, rounded clip %d, translucent color %d",
                        id, lcdAdvance, grayAdvance, rect, round, translucent);
                System.out.println(line);
                if (rect < 0 || Math.abs(round - rect) > TOLERANCE || Math.abs(translucent - rect) > TOLERANCE) {
                    failures.add(line);
                }
            }
        }
        if (sensitive == 0) {
            throw new SkippedException("no installed font and scale where the LCD (GDI) and grayscale advances differ");
        }
        if (!failures.isEmpty()) {
            throw new RuntimeException("the LCD-to-grayscale fallback moves the end of the text:\n"
                    + String.join("\n", failures));
        }
        System.out.println("Test passed: " + sensitive + " sensitive configuration(s)");
    }

    private static Graphics2D newGraphics(BufferedImage image, Font font, double scale) {
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, image.getWidth(), image.getHeight());
        g.scale(scale, scale);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_OFF);
        g.setFont(font);
        return g;
    }

    private static double advance(Font font, FontRenderContext frc) {
        return font.createGlyphVector(frc, TEXT).getGlyphPosition(TEXT.length()).getX();
    }

    private static int endColumn(Font font, double scale, Shape clip, Color color) {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = newGraphics(image, font, scale);
        g.clip(clip);
        g.setColor(color);
        g.drawString(TEXT, 10, 40);
        g.dispose();
        for (int x = WIDTH - 1; x >= 0; x--) {
            for (int y = 0; y < HEIGHT; y++) {
                if ((image.getRGB(x, y) & 0xFFFFFF) != 0xFFFFFF) {
                    return x;
                }
            }
        }
        return -1;
    }
}
