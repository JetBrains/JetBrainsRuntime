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
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/*
 * @test
 * bug JBR-10955
 * @summary Glyphs of a COLRv1 colour font (e.g. Noto Color Emoji on Fedora 44) must be rendered in colour
 * @requires os.family == "linux"
 * @library /test/lib
 * @build jtreg.SkippedException
 * @run main/othervm -Djava.awt.headless=true ColrV1GlyphTest
 */
public class ColrV1GlyphTest {
    private static final int SIZE = 40;
    private static final int W = 120, H = 80;
    /** Candidates; the first one the font can display is drawn. */
    private static final int[] CODE_POINTS = {0x1F600, 0x1F680, 0x1F431, 0x1F525, 0x2764};
    private static final int MIN_COLOR_PIXELS = 100;

    public static void main(String[] args) throws Exception {
        List<Path> fonts = findColrV1OnlyFonts();
        if (fonts.isEmpty()) {
            throw new jtreg.SkippedException("No installed font whose only colour data is COLRv1");
        }
        List<String> failures = new ArrayList<>();
        int tested = 0;
        for (Path file : fonts) {
            Font font;
            try {
                font = Font.createFont(Font.TRUETYPE_FONT, file.toFile()).deriveFont(Font.PLAIN, SIZE);
            } catch (Exception e) {
                System.out.println(file + ": cannot load (" + e + "), ignored");
                continue;
            }
            int cp = -1;
            for (int c : CODE_POINTS) {
                if (font.canDisplay(c)) {
                    cp = c;
                    break;
                }
            }
            if (cp < 0) {
                System.out.println(file + ": none of the candidate code points is mapped, ignored");
                continue;
            }
            tested++;
            int[] counts = draw(font, cp);
            String result = String.format("%s (%s): U+%04X colour pixels=%d, dark pixels=%d",
                    file, font.getFontName(), cp, counts[0], counts[1]);
            System.out.println(result);
            if (counts[0] < MIN_COLOR_PIXELS) {
                failures.add(result);
            }
        }
        if (tested == 0) {
            throw new jtreg.SkippedException("No usable COLRv1 font: " + fonts);
        }
        if (!failures.isEmpty()) {
            throw new RuntimeException("COLRv1 glyphs were not rendered in colour:\n  "
                    + String.join("\n  ", failures));
        }
        System.out.println("PASS");
    }

    /** Returns {colour pixels, dark pixels} of the glyph drawn in black on white. */
    private static int[] draw(Font font, int cp) {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, W, H);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(Color.BLACK);
        g.setFont(font);
        g.drawString(new String(Character.toChars(cp)), 20, 60);
        g.dispose();
        int color = 0, dark = 0;
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int p = img.getRGB(x, y);
                int r = (p >> 16) & 255, gr = (p >> 8) & 255, b = p & 255;
                int max = Math.max(r, Math.max(gr, b)), min = Math.min(r, Math.min(gr, b));
                if (max - min > 60) {
                    color++;
                } else if (max < 128) {
                    dark++;
                }
            }
        }
        return new int[] {color, dark};
    }

    /**
     * Single-face TrueType/OpenType files with a COLR table of version 1 and no other colour
     * glyph data (CBDT, sbix, SVG), so a colour result can only come from COLRv1.
     */
    private static List<Path> findColrV1OnlyFonts() throws IOException {
        String home = System.getProperty("user.home");
        String[] dirs = {"/usr/share/fonts", "/usr/local/share/fonts",
                home + "/.local/share/fonts", home + "/.fonts"};
        List<Path> result = new ArrayList<>();
        for (String d : dirs) {
            Path dir = Paths.get(d);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> s = Files.walk(dir)) {
                s.filter(Files::isRegularFile)
                 .filter(p -> {
                     String n = p.getFileName().toString().toLowerCase();
                     return n.endsWith(".ttf") || n.endsWith(".otf");
                 })
                 .filter(ColrV1GlyphTest::isColrV1Only)
                 .forEach(result::add);
            }
        }
        System.out.println("COLRv1-only fonts: " + result);
        return result;
    }

    private static boolean isColrV1Only(Path file) {
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
            int version = f.readInt();
            if (version != 0x00010000 && version != 0x4F54544F /* OTTO */) {
                return false;
            }
            int numTables = f.readUnsignedShort();
            f.skipBytes(6);
            Map<String, Long> offsets = new HashMap<>();
            for (int i = 0; i < numTables; i++) {
                byte[] tag = new byte[4];
                f.readFully(tag);
                f.readInt(); // checksum
                long offset = f.readInt() & 0xFFFFFFFFL;
                f.readInt(); // length
                offsets.put(new String(tag, "ISO-8859-1"), offset);
            }
            Long colr = offsets.get("COLR");
            if (colr == null || offsets.containsKey("CBDT") || offsets.containsKey("sbix")
                    || offsets.containsKey("SVG ")) {
                return false;
            }
            f.seek(colr);
            return f.readUnsignedShort() >= 1;
        } catch (IOException e) {
            return false;
        }
    }
}
