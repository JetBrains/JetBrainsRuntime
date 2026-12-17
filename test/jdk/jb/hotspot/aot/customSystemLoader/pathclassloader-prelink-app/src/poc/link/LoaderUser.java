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

// Passes a PluginLikeLoader where a ClassLoader is expected: its verification constraint names a class
// outside the published set, so its linking result cannot be decided during the AOT assembly.
public final class LoaderUser {
    public static String describe() {
        ClassLoader loader = new PluginLikeLoader();
        return loader.getClass().getSimpleName() + "->" + parentName(loader);
    }

    private static String parentName(ClassLoader loader) {
        return loader.getParent() == null ? "boot" : loader.getParent().getName();
    }
}
