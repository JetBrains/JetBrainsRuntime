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
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 *
 */

package poc.mh;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import jdk.test.whitebox.WhiteBox;

public class MhApp {
    public static void main(String[] args) throws Throwable {
        // Before any use of Holder: which of its method CP entries are already resolved (archived)?
        System.out.println("HOLDER_RESOLVED_BEFORE_USE methods=" + WhiteBox.getWhiteBox().getResolvedMethodEntriesCount(Holder.class));
        if (Holder.class.getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new AssertionError("Holder is not defined by the system loader");
        }
        MethodHandle length = MethodHandles.lookup().findVirtual(String.class, "length", MethodType.methodType(int.class));
        Holder h = new Holder();
        try {
            System.out.println("INVOKE_RESULT " + h.call(length, "abcd"));
        } catch (Throwable t) {
            System.out.println("INVOKE_FAILED " + t);
            t.printStackTrace(System.out);
        }
        System.out.println("MH_APP_COMPLETED");
    }
}
