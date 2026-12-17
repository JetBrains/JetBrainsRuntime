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

package poc.jvmci;

import java.util.concurrent.atomic.AtomicBoolean;

import jdk.vm.ci.code.CompilationRequest;
import jdk.vm.ci.code.CompilationRequestResult;
import jdk.vm.ci.runtime.JVMCICompiler;
import jdk.vm.ci.runtime.JVMCICompilerFactory;
import jdk.vm.ci.runtime.JVMCIRuntime;
import jdk.vm.ci.services.JVMCIServiceLocator;

// A JVMCI compiler that installs nothing (as compiler/jvmci/common/JVMCIHelpers.java). It reports its
// creation and its first compilation request, so a test can tell that the JVMCI compiler is in use.
public class TestCompilerLocator extends JVMCIServiceLocator {
    static final AtomicBoolean requested = new AtomicBoolean();

    @Override
    public <S> S getProvider(Class<S> service) {
        if (service == JVMCICompilerFactory.class) {
            return service.cast(new JVMCICompilerFactory() {
                @Override
                public String getCompilerName() {
                    return "PocTestCompiler";
                }

                @Override
                public JVMCICompiler createCompiler(JVMCIRuntime runtime) {
                    System.out.println("TEST_JVMCI_COMPILER_CREATED");
                    return new JVMCICompiler() {
                        @Override
                        public CompilationRequestResult compileMethod(CompilationRequest request) {
                            if (requested.compareAndSet(false, true)) {
                                System.out.println("TEST_JVMCI_COMPILE_REQUEST " + request.getMethod().getName());
                            }
                            return () -> "not compiled by the test compiler";
                        }
                    };
                }
            });
        }
        return null;
    }
}
