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

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.Image;
import java.awt.Transparency;
import java.awt.image.BufferedImage;
import java.awt.image.VolatileImage;
import java.util.function.Function;

/*
 * @test
 * @key headful
 * @summary Regression test for JBR-10902: a scaled drawImage whose source rect reaches outside the source draws
 *          only the part inside, at the proportional place, on a Skia surface as on the software loops: from a
 *          software image and from an accelerated one.
 * @requires os.family == "windows"
 * @library /test/lib
 * @modules java.desktop/sun.java2d java.desktop/sun.java2d.skia
 * @run main/othervm -Dsun.java2d.skia=true -Dsun.java2d.uiScale=1 SKScaledBlitSourceBoundsTest
 */

/*
 * Each case scales its source rect so that the clipped part's edges land on whole pixels, so the Skia
 * surface must match the software loops exactly. The top row draws software images (uploaded per blit:
 * new images, never cached as textures), the bottom row volatile images (Skia surfaces).
 */

private static final int SOURCE_SIZE = 40;
private static final int CELL = 80;
private static final int CELL_INSET = 10;
private static final int CASES = 3;
private static final int WIDTH = CASES * CELL;
private static final int HEIGHT = 2 * CELL;
/** Every edge lands on a whole pixel and the colors are solid: nothing but placement can differ. */
private static final int TOLERANCE = 0;

/**
 * A source rect in source coordinates and its destination size: around the whole source at half size
 * (as in sun/java2d/OpenGL/ScaleParamsOOB), past one edge at full size, past two edges at double size.
 */
private record Case(int sx1, int sy1, int sx2, int sy2, int width, int height) {
}

private static final Case[] CASE_LIST = {
        new Case(-40, -40, 80, 80, 60, 60),
        new Case(-20, 0, 40, 40, 60, 40),
        new Case(20, -10, 50, 20, 60, 60),
};

void main() throws Exception {
    GraphicsConfiguration graphicsConfig = PipelineComparison.defaultConfiguration();
    PipelineComparison.requireSkiaSurfaces(graphicsConfig);
    BufferedImage reference = PipelineComparison.softwareReference(WIDTH, HEIGHT,
            graphics -> paintScene(graphics, _ -> twoTone(), _ -> twoTone()));

    VolatileImage destination = graphicsConfig.createCompatibleVolatileImage(WIDTH, HEIGHT, Transparency.OPAQUE);
    VolatileImage accelerated = graphicsConfig.createCompatibleVolatileImage(SOURCE_SIZE, SOURCE_SIZE,
                                                                             Transparency.OPAQUE);
    BufferedImage actual = PipelineComparison.keepingContents(graphicsConfig, () -> {
        Graphics2D sourceGraphics = accelerated.createGraphics();
        try {
            sourceGraphics.drawImage(twoTone(), 0, 0, null);
        } finally {
            sourceGraphics.dispose();
        }
        return PipelineComparison.rendered(destination,
                graphics -> paintScene(graphics, _ -> twoTone(), _ -> accelerated));
    }, destination, accelerated);

    PipelineComparison.Difference difference = PipelineComparison.compare(reference, actual, TOLERANCE);
    System.out.println(difference.beyond() + " pixels differ from the software loops, max " + difference.max()
                       + " levels");
    if (difference.beyond() > 0) {
        PipelineComparison.printDifferenceMap(reference, actual, TOLERANCE);
        throw new RuntimeException("scaled blits with source rects outside the source differ from the software loops in "
                + difference.beyond() + " pixels (max " + difference.max() + " levels)");
    }
    System.out.println("PASSED");
}

/** A white background, then each case once from the top row's source and once from the bottom row's. */
private static void paintScene(Graphics2D graphics, Function<Case, Image> topSource, Function<Case, Image> bottomSource) {
    graphics.setColor(Color.WHITE);
    graphics.fillRect(0, 0, WIDTH, HEIGHT);
    for (int index = 0; index < CASES; index++) {
        Case blit = CASE_LIST[index];
        int x = index * CELL + CELL_INSET;
        draw(graphics, topSource.apply(blit), blit, x, CELL_INSET);
        draw(graphics, bottomSource.apply(blit), blit, x, CELL + CELL_INSET);
    }
}

private static void draw(Graphics2D graphics, Image source, Case blit, int x, int y) {
    graphics.drawImage(source, x, y, x + blit.width(), y + blit.height(),
                       blit.sx1(), blit.sy1(), blit.sx2(), blit.sy2(), null);
}

/** A new opaque source, red on the left half and blue on the right: the halves show where the clipped part lands. */
private static BufferedImage twoTone() {
    BufferedImage image = new BufferedImage(SOURCE_SIZE, SOURCE_SIZE, BufferedImage.TYPE_INT_RGB);
    Graphics2D graphics = image.createGraphics();
    try {
        graphics.setColor(Color.RED);
        graphics.fillRect(0, 0, SOURCE_SIZE / 2, SOURCE_SIZE);
        graphics.setColor(Color.BLUE);
        graphics.fillRect(SOURCE_SIZE / 2, 0, SOURCE_SIZE / 2, SOURCE_SIZE);
    } finally {
        graphics.dispose();
    }
    return image;
}
