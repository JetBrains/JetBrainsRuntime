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

import com.intellij.util.lang.UrlClassLoader;

// Its super class is defined by the builtin application loader (the delegated com.intellij.util.lang
// package), so it is not AOT-linked for the custom system loader and stays on the ordinary path.
public final class PluginLikeLoader extends UrlClassLoader {
    public PluginLikeLoader() {
        super(UrlClassLoader.build().parent(ClassLoader.getPlatformClassLoader()), false);
        // A klass entry to a builtin class that is not a supertype (resolved during the training): not archived for
        // a class that is not AOT-linked (PathClassLoaderAOTPrelink).
        plugins = new java.util.ArrayList<>();
    }

    final java.util.List<String> plugins;
}
