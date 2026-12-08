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
 * @summary JBR-10947 Checks that the first use of a font reads a small font file in one request
 * @modules jdk.jfr
 * @run main/othervm ${test.main.class}
 */

import java.awt.Font;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import jdk.jfr.consumer.RecordingStream;

public class FontFilePrefetchTest {
    public static void main(String[] args) throws Exception {
        Path fontFile = Path.of(System.getProperty("java.home"), "lib", "fonts", "JetBrainsMono-Regular.ttf");
        long size = Files.size(fontFile);
        Font font = Font.createFont(Font.TRUETYPE_FONT, fontFile.toFile()).deriveFont(12f);

        AtomicBoolean readInOneRequest = new AtomicBoolean();
        try (RecordingStream stream = new RecordingStream()) {
            stream.enable("jdk.FileRead").withThreshold(Duration.ZERO).withoutStackTrace();
            stream.onEvent("jdk.FileRead", event -> {
                if (fontFile.toString().equals(event.getString("path")) && event.getLong("bytesRead") == size) {
                    readInOneRequest.set(true);
                }
            });
            stream.startAsync();
            new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics().getFontMetrics(font).stringWidth("text");
            stream.stop();
        }

        if (!readInOneRequest.get()) {
            throw new RuntimeException("No read of all " + size + " bytes of " + fontFile);
        }
    }
}
