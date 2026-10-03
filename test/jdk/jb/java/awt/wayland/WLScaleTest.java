/*
 * Copyright (c) 2026, JetBrains s.r.o.. All rights reserved.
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
 * @summary Verifies WLScale arithmetic: surface to buffer size conversion rounds halfway cases
 *          away from zero as wp_fractional_scale_v1 requires, and the surface scale estimate
 *          matches the known output configurations
 * @requires os.family == "linux"
 * @modules java.desktop/sun.awt.wl
 * @run main WLScaleTest
 */

import sun.awt.wl.WLScale;

import java.awt.Dimension;
import java.math.BigDecimal;
import java.math.RoundingMode;

public class WLScaleTest {
    public static void main(String[] args) {
        testSurfaceToPixel();
        testHalfwayCases();
        testEstimate();
    }

    /**
     * Every scale wp_fractional_scale_v1 can express up to 500%, every size up to 8000,
     * against an exact decimal reference.
     */
    private static void testSurfaceToPixel() {
        int errors = 0;
        for (int num = 1; num <= 5 * WLScale.SCALE_DEN; num++) {
            WLScale scale = scaleOf(num);
            for (int size = 0; size <= 8000; size++) {
                int expected = BigDecimal.valueOf(size * (long) num)
                        // HALF_UP == half away from zero for the non-negative values here
                        .divide(BigDecimal.valueOf(WLScale.SCALE_DEN), 0, RoundingMode.HALF_UP)
                        .intValueExact();
                int actual = scale.surfaceToPixelDimension(size);
                if (actual != expected) {
                    if (++errors <= 10) {
                        System.err.printf("surfaceToPixelDimension(%d) at %d/%d: expected %d, got %d%n",
                                size, num, WLScale.SCALE_DEN, expected, actual);
                    }
                }
            }
        }
        if (errors > 0) {
            throw new RuntimeException(errors + " surface sizes convert to a wrong buffer size");
        }
    }

    /**
     * Exact halves must round up; the buffer is then one pixel larger than the area rendering
     * covers at that scale, which the toolkit has to clear (JBR-10582 review).
     */
    private static void testHalfwayCases() {
        // 51 units at 150% -> 76.5 -> 77 pixels
        assertEquals(77, scaleOf(180).surfaceToPixelDimension(51), "51 at 150%");
        // 201 units at 150% -> 301.5 -> 302 pixels
        assertEquals(302, scaleOf(180).surfaceToPixelDimension(201), "201 at 150%");
        // 50 units at 115% -> 57.5 -> 58 pixels (57.49999... in double arithmetic)
        assertEquals(58, scaleOf(138).surfaceToPixelDimension(50), "50 at 115%");
        // 2 units at 125% -> 2.5 -> 3 pixels
        assertEquals(3, scaleOf(150).surfaceToPixelDimension(2), "2 at 125%");
    }

    private static void testEstimate() {
        // Exact ratios
        assertEquals(180, estimate(3840, 2160, 2560, 1440, 2), "4K at 150%");
        assertEquals(320, estimate(3840, 2400, 1440, 900, 3), "WQUXGA at 266.67%");
        assertEquals(240, estimate(3840, 2160, 1920, 1080, 2), "4K at 200%");
        assertEquals(120, estimate(1920, 1080, 1920, 1080, 1), "FHD at 100%");
        // The logical size is rounded, the ratio is approximate: 1920 / 1097 = 1.75023 -> 1.75
        assertEquals(210, estimate(1920, 1080, 1097, 617, 2), "FHD at 175%");
        // A portrait output must use its height, the larger dimension
        assertEquals(180, estimate(2160, 3840, 1440, 2560, 2), "4K portrait at 150%");
        // No logical size: fall back to the wl_output integer scale
        assertEquals(240, WLScale.estimateSurfaceScaleNum(new Dimension(3840, 2160), null, 2),
                "no logical size");
        assertEquals(240, estimate(3840, 2160, 0, 0, 2), "degenerate logical size");
    }

    private static WLScale scaleOf(int num) {
        int display = (num + WLScale.SCALE_DEN - 1) / WLScale.SCALE_DEN;
        return new WLScale(display, num, (double) num / WLScale.SCALE_DEN);
    }

    private static int estimate(int pw, int ph, int lw, int lh, int displayScale) {
        return WLScale.estimateSurfaceScaleNum(new Dimension(pw, ph), new Dimension(lw, lh), displayScale);
    }

    private static void assertEquals(int expected, int actual, String what) {
        if (expected != actual) {
            throw new RuntimeException(what + ": expected " + expected + ", got " + actual);
        }
    }
}
