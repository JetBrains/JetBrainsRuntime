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

import java.io.IOException;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.spi.FileSystemProvider;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

public class CustomBootIndyProvider extends FileSystemProvider {
    private static final Supplier<String> BOOT_VALUE = () -> "bootstrap";
    private final FileSystemProvider delegate;

    public CustomBootIndyProvider(FileSystemProvider delegate) {
        this.delegate = delegate;
        if (!BOOT_VALUE.get().equals("bootstrap")) {
            throw new AssertionError("Incorrect bootstrap lambda");
        }
        System.setProperty("test.boot.provider.constructed", "true");
        System.out.println("BOOT_PROVIDER_CONSTRUCTED");
    }

    public static String value() { return BOOT_VALUE.get(); }

    public static Class<?> lambdaClass() { return BOOT_VALUE.getClass(); }

    // The test needs provider initialization, not a separate Path implementation.
    @Override public String getScheme() { return delegate.getScheme(); }
    @Override public FileSystem newFileSystem(URI uri, Map<String, ?> env) throws IOException {
        return delegate.newFileSystem(uri, env);
    }
    @Override public FileSystem getFileSystem(URI uri) { return delegate.getFileSystem(uri); }
    @Override public Path getPath(URI uri) { return delegate.getPath(uri); }
    @Override public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options,
                                                       FileAttribute<?>... attributes) throws IOException {
        return delegate.newByteChannel(path, options, attributes);
    }
    @Override public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter)
        throws IOException {
        return delegate.newDirectoryStream(dir, filter);
    }
    @Override public void createDirectory(Path dir, FileAttribute<?>... attributes) throws IOException {
        delegate.createDirectory(dir, attributes);
    }
    @Override public void delete(Path path) throws IOException { delegate.delete(path); }
    @Override public void copy(Path source, Path target, CopyOption... options) throws IOException {
        delegate.copy(source, target, options);
    }
    @Override public void move(Path source, Path target, CopyOption... options) throws IOException {
        delegate.move(source, target, options);
    }
    @Override public boolean isSameFile(Path first, Path second) throws IOException {
        return delegate.isSameFile(first, second);
    }
    @Override public boolean isHidden(Path path) throws IOException { return delegate.isHidden(path); }
    @Override public java.nio.file.FileStore getFileStore(Path path) throws IOException {
        return delegate.getFileStore(path);
    }
    @Override public void checkAccess(Path path, AccessMode... modes) throws IOException {
        delegate.checkAccess(path, modes);
    }
    @Override public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type,
                                                                       LinkOption... options) {
        return delegate.getFileAttributeView(path, type, options);
    }
    @Override public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type,
                                                                     LinkOption... options) throws IOException {
        return delegate.readAttributes(path, type, options);
    }
    @Override public Map<String, Object> readAttributes(Path path, String attributes,
                                                       LinkOption... options) throws IOException {
        return delegate.readAttributes(path, attributes, options);
    }
    @Override public void setAttribute(Path path, String attribute, Object value,
                                      LinkOption... options) throws IOException {
        delegate.setAttribute(path, attribute, value, options);
    }
}
