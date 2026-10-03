/*
 * Copyright 2026 JetBrains s.r.o.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

/*
 * @test
 * @summary Verifies that WLScale converts surface sizes to buffer sizes exactly,
 *          rounding halfway cases away from zero as wp_fractional_scale_v1 requires
 * @requires os.family == "linux"
 * @modules java.desktop/sun.awt.wl
 * @run main WLScaleTest
 */

import sun.awt.wl.WLScale;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class WLScaleTest {
    public static void main(String[] args) {
        int errors = 0;

        // All the scales wp_fractional_scale_v1 can express up to 500%, every size up to 8000
        for (int num = 1; num <= 5 * WLScale.SCALE_DEN; num++) {
            int display = (num + WLScale.SCALE_DEN - 1) / WLScale.SCALE_DEN;
            WLScale scale = new WLScale(display, num, (double) num / WLScale.SCALE_DEN);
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
}
