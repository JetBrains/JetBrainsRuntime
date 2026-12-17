/*
 * Copyright (c) 2026, JetBrains s.r.o. All rights reserved.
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

package poc.link;

import java.io.IOException;
import java.io.StreamTokenizer;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

public class Registry {
    private final List<Shape> shapes = new ArrayList<>();
    private Shape largest;
    private AbstractShape lastAbstract;
    private long numbers;
    public int count;

    public void add(Shape shape) {
        shapes.add(shape);
        count++;
        if (largest == null || shape.area() > largest.area()) {
            largest = shape;
        }
    }

    public void addAbstract(AbstractShape shape) {
        lastAbstract = shape;
        add(shape);
    }

    public void addNumber(Number number) {
        numbers += number.longValue();
    }

    public int totalArea() {
        int total = 0;
        for (int i = 0; i < shapes.size(); i++) {
            total += shapes.get(i).area();
        }
        return total;
    }

    public String kinds() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < shapes.size(); i++) {
            sb.append(shapes.get(i).kind()).append(',');
        }
        return sb.toString();
    }

    public String summary() {
        checkTokenizerFields();
        return kinds() + " total=" + totalArea() + " largest=" + largest.area() + " last=" + lastAbstract.kind()
               + " numbers=" + numbers + " count=" + count;
    }

    private static void checkTokenizerFields() {
        StreamTokenizer tokenizer = new StreamTokenizer(new StringReader("word"));
        try {
            tokenizer.nextToken();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        if (tokenizer.ttype != StreamTokenizer.TT_WORD || !"word".equals(tokenizer.sval)) {
            throw new AssertionError("unexpected token");
        }
    }
}
