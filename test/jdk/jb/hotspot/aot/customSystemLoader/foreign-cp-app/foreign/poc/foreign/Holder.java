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

package poc.foreign;

import java.util.ArrayList;
import poc.fcp.Shared;

// Defined by a URLClassLoader: its CP entries follow the upstream policy for unregistered classes.
public class Holder extends Base {
    int count;

    public String run() {
        ArrayList<String> list = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            count++;          // getfield/putfield poc/foreign/Holder.count
            width += 2;       // an inherited field, through the holder: poc/foreign/Holder.width
            list.add("x");
        }
        return count + ":" + width + ":" + list.size() + ":" + new Shared().id();
    }
}
