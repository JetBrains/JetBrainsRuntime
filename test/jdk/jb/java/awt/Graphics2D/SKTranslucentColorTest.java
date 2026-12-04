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

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.Image;
import java.awt.Transparency;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.awt.image.VolatileImage;

/*
 * @test
 * @key headful
 * @summary A translucent color filled under Src onto a translucent Skia surface stores the premultiplied pixel
 *          the software loops store, at every alpha (as java/awt/image/DrawImage/IncorrectAlphaSurface2SW expects).
 * @requires os.family == "windows"
 * @library /test/lib
 * @modules java.desktop/sun.java2d java.desktop/sun.java2d.skia
 * @run main/othervm -Dsun.java2d.skia=true -Dsun.java2d.uiScale=1 SKTranslucentColorTest
 */

/*
 * Java2D hands the pipelines the color premultiplied; a GPU stores what the paint color premultiplies to, which
 * is the same pixel only if that color is exact (an 8-bit straight color lands up to half a level off, and the
 * GPU may round that either way). Each fill is read back on its own: fills of several colors share one draw, with
 * 8-bit colors per vertex, which this test does not cover.
 */

private static final int SIZE = 2;
/** Channel values per alpha: spread over the range, the channel's maximum (the alpha) among them. */
private static final int[][] CHANNELS = {{255, 0, 128}, {23, 127, 189}, {201, 77, 9}, {64, 250, 160}};
/** Every alpha but the ends, which store the color exactly anyway. */
private static final int FIRST_ALPHA = 1;
private static final int LAST_ALPHA = 254;

void main() throws Exception {
    GraphicsConfiguration graphicsConfig = PipelineComparison.defaultConfiguration();
    PipelineComparison.requireSkiaSurfaces(graphicsConfig);
    VolatileImage surface = graphicsConfig.createCompatibleVolatileImage(SIZE, SIZE, Transparency.TRANSLUCENT);

    int mismatches = 0;
    for (int alpha = FIRST_ALPHA; alpha <= LAST_ALPHA; alpha++) {
        for (int[] channels : CHANNELS) {
            Color color = new Color(channels[0], channels[1], channels[2], alpha);
            int expected = premultiplied(fill(new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB_PRE), color));
            int actual = PipelineComparison.keepingContents(graphicsConfig,
                    () -> premultiplied(fill(surface, color).getSnapshot()), surface);
            if (actual != expected) {
                if (mismatches++ < 20) {
                    System.out.printf("color %s alpha %d: expected %08x, got %08x%n", color, alpha, expected, actual);
                }
            }
        }
    }
    if (mismatches > 0) {
        throw new RuntimeException(mismatches + " translucent colors store another premultiplied pixel than the software loops");
    }
    System.out.println("PASSED");
}

/** The image, filled with the color under Src. */
private static <T extends Image> T fill(T image, Color color) {
    Graphics2D graphics = (Graphics2D) image.getGraphics();
    try {
        graphics.setComposite(AlphaComposite.Src);
        graphics.setColor(color);
        graphics.fillRect(0, 0, SIZE, SIZE);
    } finally {
        graphics.dispose();
    }
    return image;
}

/** The image's top left pixel, premultiplied: copied under Src, which keeps it as it is for a premultiplied image. */
private static int premultiplied(Image image) {
    BufferedImage copy = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB_PRE);
    Graphics2D graphics = copy.createGraphics();
    try {
        graphics.setComposite(AlphaComposite.Src);
        graphics.drawImage(image, 0, 0, null);
    } finally {
        graphics.dispose();
    }
    return ((DataBufferInt) copy.getRaster().getDataBuffer()).getData()[0];
}
