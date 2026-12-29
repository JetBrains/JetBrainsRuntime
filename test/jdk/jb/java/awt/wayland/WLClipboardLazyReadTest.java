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
 * @summary JBR-10750: Wayland clipboard getContents() must fetch formats lazily without holding
 *          the WLClipboard monitor during pipe reads, coalesce concurrent same-format fetches,
 *          respect sun.awt.datatransfer.timeout, and handle EOF and mid-transfer stalls.
 * @requires os.family == "linux"
 * @key headful
 * @modules java.desktop/sun.awt.wl:+open
 * @library /test/lib
 * @run main/othervm/timeout=60 --enable-native-access=ALL-UNNAMED WLClipboardLazyReadTest
 */

import jdk.test.lib.process.ProcessTools;
import jtreg.SkippedException;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;
import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

public class WLClipboardLazyReadTest {
    private static final String SLOW_STRING = "jbr-10750-lazy-ok";
    private static final String PRIMARY_PAYLOAD = "jbr-10750-primary-ok";
    private static final String SLOW_PAYLOAD = "jbr-10750-slow-ok";
    private static final String TIMEOUT_PROP = "sun.awt.datatransfer.timeout";

    private static final DataFlavor UTF8_READER_FLAVOR =
            flavor("text/plain; charset=utf-8; class=java.io.Reader");
    private static final DataFlavor PRIMARY_FLAVOR =
            flavor("application/x-jbr10750-primary; class=java.io.InputStream");
    private static final DataFlavor FORBIDDEN_FLAVOR =
            flavor("application/x-jbr10750-forbidden; class=java.io.InputStream");
    private static final DataFlavor TIMEOUT_FLAVOR =
            flavor("application/x-jbr10750-timeout; class=java.io.InputStream");
    private static final DataFlavor SLOW_FLAVOR =
            flavor("application/x-jbr10750-slow; class=java.io.InputStream");
    private static final DataFlavor UNREAD_FLAVOR =
            flavor("application/x-jbr10750-unread; class=java.io.InputStream");
    private static final DataFlavor REPLACE_FLAVOR =
            flavor("application/x-jbr10750-replaced; class=java.io.InputStream");

    private static DataFlavor flavor(String mimeType) {
        try {
            return new DataFlavor(mimeType);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    public static void main(String[] args) throws Throwable {
        if (args.length > 0 && "child".equals(args[0])) {
            runChild();
            return;
        }

        String tk = Toolkit.getDefaultToolkit().getClass().getName();
        if (!"sun.awt.wl.WLToolkit".equals(tk)) {
            throw new SkippedException("toolkit is " + tk + ", not WLToolkit");
        }

        // Part A: Pipe-level tests (run on every Wayland compositor, no ext-data-control-v1 needed).
        testPipeReads();

        // Part B: End-to-end Wayland clipboard tests (skips cleanly if compositor lacks ext-data-control-v1).
        runParent();
    }

    /**
     * Exercises WLDataDevice.readAllBytesFromFd directly on OS pipes:
     * 0 B, 4096 B (initial chunk), 65536 B (max chunk), 200 KB (multi-chunk), and a mid-transfer
     * stall after a partial write (verifying waitUntilReadableImpl runs before every read).
     */
    private static void testPipeReads() throws Throwable {
        Class<?> dataDeviceClass = Class.forName("sun.awt.wl.WLDataDevice");
        Method readAll = dataDeviceClass.getDeclaredMethod("readAllBytesFromFd", int.class, int.class);
        readAll.setAccessible(true);

        Linker linker = Linker.nativeLinker();
        SymbolLookup stdlib = linker.defaultLookup();
        MethodHandle pipeFn = linker.downcallHandle(
                stdlib.findOrThrow("pipe"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        ValueLayout sizeT = (ValueLayout) linker.canonicalLayouts().get("size_t");
        MethodHandle writeFn = linker.downcallHandle(
                stdlib.findOrThrow("write"),
                FunctionDescriptor.of(sizeT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, sizeT));
        MethodHandle closeFn = linker.downcallHandle(
                stdlib.findOrThrow("close"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        // Exact EOF boundary sizes: 0 B, 4096 B, 65536 B, and 200,000 B multi-chunk
        for (int size : new int[] { 0, 4096, 65536, 200_000 }) {
            byte[] expected = patternBytes(size);
            int[] fds = openPipe(pipeFn);
            Thread writer = new Thread(() -> {
                try {
                    writeAll(writeFn, fds[1], expected);
                } catch (Throwable t) {
                    t.printStackTrace();
                } finally {
                    closeQuietly(closeFn, fds[1]);
                }
            }, "pipe-writer-" + size);
            writer.start();

            byte[] actual = invokeReadAll(readAll, fds[0], 5000);
            writer.join(5000);
            if (!Arrays.equals(expected, actual)) {
                throw new RuntimeException("Pipe read mismatch for size " + size + ": got " + actual.length + " bytes");
            }
        }

        // Mid-transfer partial-write stall: write 100 bytes, then stall without closing
        int[] stallFds = openPipe(pipeFn);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        Thread stallWriter = new Thread(() -> {
            try {
                writeAll(writeFn, stallFds[1], patternBytes(100));
                releaseWriter.await(5, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(closeFn, stallFds[1]);
            }
        }, "pipe-stall-writer");
        stallWriter.start();

        long t0 = System.nanoTime();
        try {
            invokeReadAll(readAll, stallFds[0], 250);
            throw new RuntimeException("Expected IOException on mid-transfer partial-write stall");
        } catch (IOException expected) {
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            if (elapsedMs > 2000) {
                throw new RuntimeException("Mid-transfer stall timed out too slowly: " + elapsedMs + " ms");
            }
        } finally {
            releaseWriter.countDown();
            stallWriter.join(5000);
        }

        System.out.println("Pipe tests passed (0 B, 4096 B, 65536 B, 200000 B, mid-transfer stall)");
    }

    private static int[] openPipe(MethodHandle pipeFn) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment fds = arena.allocate(ValueLayout.JAVA_INT, 2);
            int rc = (int) pipeFn.invokeExact(fds);
            if (rc != 0) {
                throw new IOException("pipe() failed with " + rc);
            }
            return new int[] {
                    fds.getAtIndex(ValueLayout.JAVA_INT, 0),
                    fds.getAtIndex(ValueLayout.JAVA_INT, 1)
            };
        }
    }

    private static void writeAll(MethodHandle writeFn, int fd, byte[] data) throws Throwable {
        if (data.length == 0) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocateFrom(ValueLayout.JAVA_BYTE, data);
            int offset = 0;
            while (offset < data.length) {
                MemorySegment slice = seg.asSlice(offset);
                int remaining = data.length - offset;
                Object count = (sizeTLayoutIs64(writeFn) ? (long) remaining : remaining);
                long written = ((Number) writeFn.invoke(fd, slice, count)).longValue();
                if (written <= 0) {
                    throw new IOException("write() returned " + written);
                }
                offset += (int) written;
            }
        }
    }

    private static boolean sizeTLayoutIs64(MethodHandle writeFn) {
        return writeFn.type().parameterType(2) == long.class;
    }

    private static void closeQuietly(MethodHandle closeFn, int fd) {
        try {
            int ignored = (int) closeFn.invokeExact(fd);
        } catch (Throwable ignored) {
        }
    }

    private static byte[] invokeReadAll(Method readAll, int fd, int timeoutMs) throws IOException {
        try {
            return (byte[]) readAll.invoke(null, fd, timeoutMs);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof IOException ioe) {
                throw ioe;
            }
            throw new RuntimeException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void runParent() throws Exception {
        ProcessBuilder pb = ProcessTools.createTestJavaProcessBuilder(
                "-Dawt.toolkit.name=WLToolkit",
                WLClipboardLazyReadTest.class.getName(),
                "child");
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process child = pb.start();
        JFrame frame = null;

        try (var toChild = new BufferedWriter(new OutputStreamWriter(child.getOutputStream(), StandardCharsets.UTF_8));
             var fromChild = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {

            expectLine(fromChild, "CHILD_READY");

            frame = showFocusedFrame("WLClipboardLazyReadTest-Parent");
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();

            // --- Case 1: Lazy getContents(), >100 ms read, concurrent coalescing, distinct-flavor caching, getData() ---
            send(toChild, "SET_LAZY");
            expectLine(fromChild, "SET_LAZY_DONE");
            if (!waitForFlavor(clipboard, FORBIDDEN_FLAVOR, 5000)) {
                throw new SkippedException("Compositor did not deliver selection from unfocused child (ext-data-control-v1 required)");
            }

            long t0 = System.nanoTime();
            Transferable t = clipboard.getContents(null);
            long getContentsMs = (System.nanoTime() - t0) / 1_000_000;

            if (t == null) {
                throw new RuntimeException("getContents() returned null");
            }
            if (!t.isDataFlavorSupported(DataFlavor.stringFlavor)
                    || !t.isDataFlavorSupported(UTF8_READER_FLAVOR)
                    || !t.isDataFlavorSupported(PRIMARY_FLAVOR)
                    || !t.isDataFlavorSupported(FORBIDDEN_FLAVOR)) {
                throw new RuntimeException("Missing expected flavors: " + Arrays.toString(t.getTransferDataFlavors()));
            }
            if (t.isDataFlavorSupported(null)) {
                throw new RuntimeException("isDataFlavorSupported(null) must return false");
            }
            try {
                t.getTransferData(null);
                throw new RuntimeException("getTransferData(null) must throw UnsupportedFlavorException");
            } catch (UnsupportedFlavorException expected) {
                // expected
            }

            int[] statsBefore = queryStats(toChild, fromChild);
            if (statsBefore[0] != 0 || statsBefore[1] != 0) {
                throw new RuntimeException("getContents() eagerly fetched data: primary=" + statsBefore[0]
                        + ", forbidden=" + statsBefore[1] + ", elapsed=" + getContentsMs + " ms");
            }

            // Concurrent same-format reads must coalesce into a single Wayland pipe transfer
            CyclicBarrier barrier = new CyclicBarrier(2);
            FutureTask<String> f1 = new FutureTask<>(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return new String(readFlavorBytes(t, PRIMARY_FLAVOR), StandardCharsets.UTF_8);
            });
            FutureTask<String> f2 = new FutureTask<>(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return new String(readFlavorBytes(t, PRIMARY_FLAVOR), StandardCharsets.UTF_8);
            });
            new Thread(f1, "concurrent-fetch-1").start();
            new Thread(f2, "concurrent-fetch-2").start();
            if (!PRIMARY_PAYLOAD.equals(f1.get(5, TimeUnit.SECONDS))
                    || !PRIMARY_PAYLOAD.equals(f2.get(5, TimeUnit.SECONDS))) {
                throw new RuntimeException("Concurrent PRIMARY_FLAVOR reads returned unexpected payload");
            }

            // Two distinct DataFlavors sharing the same native UTF-8 format must trigger at most 1 fetch
            int stringBefore = queryStats(toChild, fromChild)[2];
            String asString = (String) t.getTransferData(DataFlavor.stringFlavor);
            String asReader = readAllChars((Reader) t.getTransferData(UTF8_READER_FLAVOR));
            int stringAfter = queryStats(toChild, fromChild)[2];
            if (!SLOW_STRING.equals(asString) || !SLOW_STRING.equals(asReader)) {
                throw new RuntimeException("Unexpected UTF-8 data: string='" + asString + "', reader='" + asReader + "'");
            }
            if (stringAfter - stringBefore > 1) {
                throw new RuntimeException("Distinct flavors sharing one native format fetched "
                        + (stringAfter - stringBefore) + " times");
            }

            // Direct Clipboard.getData() path
            String viaGetData = new String(((InputStream) clipboard.getData(PRIMARY_FLAVOR)).readAllBytes(), StandardCharsets.UTF_8);
            if (!PRIMARY_PAYLOAD.equals(viaGetData)) {
                throw new RuntimeException("Clipboard.getData(PRIMARY_FLAVOR) returned: " + viaGetData);
            }

            int[] statsAfter = queryStats(toChild, fromChild);
            if (statsAfter[0] != 2 || statsAfter[1] != 0) {
                throw new RuntimeException("Expected primary=2 (1 coalesced + 1 getData), forbidden=0; got "
                        + Arrays.toString(statsAfter));
            }
            System.out.println("Case 1 passed (getContents=" + getContentsMs + " ms, coalesced+cached+getData OK)");

            // --- Case 2: sun.awt.datatransfer.timeout is honored ---
            send(toChild, "SET_TIMEOUT");
            expectLine(fromChild, "SET_TIMEOUT_DONE");
            if (!waitForFlavor(clipboard, TIMEOUT_FLAVOR, 5000)) {
                throw new RuntimeException("Timed out waiting for TIMEOUT_FLAVOR offer");
            }

            String prevTimeout = System.getProperty(TIMEOUT_PROP);
            try {
                System.setProperty(TIMEOUT_PROP, "250");
                Transferable timeoutT = clipboard.getContents(null);
                try {
                    readFlavorBytes(timeoutT, TIMEOUT_FLAVOR);
                    throw new RuntimeException("Expected IOException timeout with sun.awt.datatransfer.timeout=250");
                } catch (IOException expected) {
                    System.out.println("Case 2 passed (timed out as expected: " + expected + ")");
                } finally {
                    send(toChild, "RELEASE_TIMEOUT");
                    expectLine(fromChild, "RELEASE_TIMEOUT_DONE");
                }

                // --- Case 3: EDT handleClipboardOffer is not blocked while receiveData is actively waiting ---
                System.setProperty(TIMEOUT_PROP, "5000");
                send(toChild, "SET_SLOW");
                expectLine(fromChild, "SET_SLOW_DONE");
                if (!waitForFlavor(clipboard, SLOW_FLAVOR, 5000)) {
                    throw new RuntimeException("Timed out waiting for SLOW_FLAVOR offer");
                }

                Transferable slowT = clipboard.getContents(null);
                FutureTask<byte[]> slowRead = new FutureTask<>(() -> readFlavorBytes(slowT, SLOW_FLAVOR));
                new Thread(slowRead, "clipboard-slow-reader").start();

                // Wait until child is blocked on slowLatch inside handleSend (child's main thread is idle).
                expectLine(fromChild, "SLOW_SEND_STARTED");

                // Replace the selection while slowRead is STILL blocked in child's handleSend.
                send(toChild, "SET_REPLACED");
                expectLine(fromChild, "SET_REPLACED_DONE");

                // Proves handleClipboardOffer() ran on parent's EDT without contending on WLClipboard monitor:
                if (!waitForFlavor(clipboard, REPLACE_FLAVOR, 5000)) {
                    throw new RuntimeException("Replacement offer did not arrive while pipe read was blocked (EDT blocked?)");
                }
                SwingUtilities.invokeAndWait(() -> {});

                // Now unblock the child's slow send and verify the in-flight read completes cleanly.
                send(toChild, "RELEASE_SLOW");
                expectLine(fromChild, "RELEASE_SLOW_DONE");

                String slowText = new String(slowRead.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
                if (!SLOW_PAYLOAD.equals(slowText)) {
                    throw new RuntimeException("Unexpected slow payload: " + slowText);
                }

                // Cached flavor remains readable even after offer replacement.
                String cachedAfterReplace = new String(readFlavorBytes(slowT, SLOW_FLAVOR), StandardCharsets.UTF_8);
                if (!SLOW_PAYLOAD.equals(cachedAfterReplace)) {
                    throw new RuntimeException("Cached flavor failed after offer replacement: " + cachedAfterReplace);
                }

                // Uncached flavor on the superseded transferable must fail instead of reading the new selection.
                try {
                    readFlavorBytes(slowT, UNREAD_FLAVOR);
                    throw new RuntimeException("Expected IOException for uncached flavor of superseded transferable");
                } catch (IOException expected) {
                    // expected
                }
                System.out.println("Case 3 passed (EDT processed new offer while pipe read was blocked; cache/invalidation OK)");
            } finally {
                if (prevTimeout == null) {
                    System.clearProperty(TIMEOUT_PROP);
                } else {
                    System.setProperty(TIMEOUT_PROP, prevTimeout);
                }
            }

            send(toChild, "QUIT");
            if (!child.waitFor(10, TimeUnit.SECONDS) || child.exitValue() != 0) {
                throw new RuntimeException("Child exited abnormally: " + (child.isAlive() ? "alive" : child.exitValue()));
            }
        } finally {
            child.destroyForcibly();
            if (frame != null) {
                JFrame toDispose = frame;
                SwingUtilities.invokeLater(toDispose::dispose);
            }
        }
    }

    private static void runChild() throws Exception {
        Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
        AtomicInteger primaryRequests = new AtomicInteger();
        AtomicInteger forbiddenRequests = new AtomicInteger();
        AtomicInteger stringRequests = new AtomicInteger();
        CountDownLatch[] timeoutLatch = { new CountDownLatch(1) };
        CountDownLatch[] slowLatch = { new CountDownLatch(1) };

        try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
             var out = new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8))) {

            send(out, "CHILD_READY");

            String cmd;
            while ((cmd = in.readLine()) != null) {
                switch (cmd) {
                    case "SET_LAZY" -> {
                        primaryRequests.set(0);
                        forbiddenRequests.set(0);
                        stringRequests.set(0);
                        Map<DataFlavor, Supplier<Object>> map = new LinkedHashMap<>();
                        map.put(DataFlavor.stringFlavor, () -> {
                            stringRequests.incrementAndGet();
                            sleepQuietly(350);
                            return SLOW_STRING;
                        });
                        map.put(PRIMARY_FLAVOR, () -> {
                            primaryRequests.incrementAndGet();
                            sleepQuietly(350);
                            return new ByteArrayInputStream(PRIMARY_PAYLOAD.getBytes(StandardCharsets.UTF_8));
                        });
                        map.put(FORBIDDEN_FLAVOR, () -> {
                            forbiddenRequests.incrementAndGet();
                            return new ByteArrayInputStream("forbidden".getBytes(StandardCharsets.UTF_8));
                        });
                        setAndSync(clipboard, new MapTransferable(map));
                        send(out, "SET_LAZY_DONE");
                    }
                    case "STATS" -> send(out, "STATS " + primaryRequests.get() + " "
                            + forbiddenRequests.get() + " " + stringRequests.get());
                    case "SET_TIMEOUT" -> {
                        timeoutLatch[0] = new CountDownLatch(1);
                        CountDownLatch latch = timeoutLatch[0];
                        setAndSync(clipboard, new MapTransferable(Map.of(TIMEOUT_FLAVOR, () -> {
                            awaitQuietly(latch, 5000);
                            return new ByteArrayInputStream("late".getBytes(StandardCharsets.UTF_8));
                        })));
                        send(out, "SET_TIMEOUT_DONE");
                    }
                    case "RELEASE_TIMEOUT" -> {
                        timeoutLatch[0].countDown();
                        send(out, "RELEASE_TIMEOUT_DONE");
                    }
                    case "SET_SLOW" -> {
                        slowLatch[0] = new CountDownLatch(1);
                        CountDownLatch latch = slowLatch[0];
                        AtomicBoolean started = new AtomicBoolean();
                        Map<DataFlavor, Supplier<Object>> map = new LinkedHashMap<>();
                        map.put(SLOW_FLAVOR, () -> {
                            if (started.compareAndSet(false, true)) {
                                try {
                                    send(out, "SLOW_SEND_STARTED");
                                } catch (IOException ignored) {
                                }
                            }
                            awaitQuietly(latch, 10000);
                            return new ByteArrayInputStream(SLOW_PAYLOAD.getBytes(StandardCharsets.UTF_8));
                        });
                        map.put(UNREAD_FLAVOR, () -> new ByteArrayInputStream("unread".getBytes(StandardCharsets.UTF_8)));
                        setAndSync(clipboard, new MapTransferable(map));
                        send(out, "SET_SLOW_DONE");
                    }
                    case "SET_REPLACED" -> {
                        setAndSync(clipboard, new MapTransferable(Map.of(
                                REPLACE_FLAVOR, () -> new ByteArrayInputStream("replaced".getBytes(StandardCharsets.UTF_8)))));
                        send(out, "SET_REPLACED_DONE");
                    }
                    case "RELEASE_SLOW" -> {
                        slowLatch[0].countDown();
                        send(out, "RELEASE_SLOW_DONE");
                    }
                    case "QUIT" -> {
                        return;
                    }
                    default -> throw new IllegalArgumentException("Unknown command: " + cmd);
                }
            }
        }
    }

    private static final class MapTransferable implements Transferable {
        private final Map<DataFlavor, Supplier<Object>> data;
        private final DataFlavor[] flavors;

        MapTransferable(Map<DataFlavor, Supplier<Object>> data) {
            this.data = data;
            this.flavors = data.keySet().toArray(new DataFlavor[0]);
        }

        @Override
        public DataFlavor[] getTransferDataFlavors() {
            return flavors.clone();
        }

        @Override
        public boolean isDataFlavorSupported(DataFlavor flavor) {
            return data.containsKey(flavor);
        }

        @Override
        public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
            Supplier<Object> supplier = data.get(flavor);
            if (supplier == null) {
                throw new UnsupportedFlavorException(flavor);
            }
            return supplier.get();
        }
    }

    private static void setAndSync(Clipboard clipboard, Transferable t) {
        clipboard.setContents(t, null);
        Toolkit.getDefaultToolkit().sync();
    }

    private static JFrame showFocusedFrame(String title) throws Exception {
        CountDownLatch focused = new CountDownLatch(1);
        JFrame[] holder = new JFrame[1];
        SwingUtilities.invokeAndWait(() -> {
            JFrame f = new JFrame(title);
            f.add(new JLabel("  " + title + "  "));
            f.setSize(300, 100);
            f.setLocationRelativeTo(null);
            f.addWindowFocusListener(new WindowAdapter() {
                @Override
                public void windowGainedFocus(WindowEvent e) {
                    focused.countDown();
                }
            });
            f.setVisible(true);
            holder[0] = f;
        });
        focused.await(3, TimeUnit.SECONDS);
        Thread.sleep(200);
        return holder[0];
    }

    private static boolean waitForFlavor(Clipboard clipboard, DataFlavor flavor, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            try {
                if (clipboard.isDataFlavorAvailable(flavor)) {
                    return true;
                }
            } catch (IllegalStateException ignored) {
            }
            Thread.sleep(50);
        }
        return false;
    }

    private static int[] queryStats(BufferedWriter toChild, BufferedReader fromChild) throws IOException {
        send(toChild, "STATS");
        String line = readLine(fromChild);
        if (!line.startsWith("STATS ")) {
            throw new RuntimeException("Expected STATS line, got: " + line);
        }
        String[] parts = line.split(" ");
        return new int[] {
                Integer.parseInt(parts[1]),
                Integer.parseInt(parts[2]),
                Integer.parseInt(parts[3])
        };
    }

    private static byte[] readFlavorBytes(Transferable t, DataFlavor flavor)
            throws UnsupportedFlavorException, IOException {
        try (InputStream is = (InputStream) t.getTransferData(flavor)) {
            return is.readAllBytes();
        }
    }

    private static String readAllChars(Reader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Reader r = reader) {
            char[] buf = new char[256];
            int n;
            while ((n = r.read(buf)) >= 0) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    private static byte[] patternBytes(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        return data;
    }

    private static void send(BufferedWriter out, String line) throws IOException {
        synchronized (out) {
            out.write(line);
            out.newLine();
            out.flush();
        }
    }

    private static String readLine(BufferedReader in) throws IOException {
        String line = in.readLine();
        if (line == null) {
            throw new IOException("Unexpected EOF from child process");
        }
        return line;
    }

    private static void expectLine(BufferedReader in, String expected) throws IOException {
        String line = readLine(in);
        if (!expected.equals(line)) {
            throw new RuntimeException("Expected '" + expected + "', got '" + line + "'");
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitQuietly(CountDownLatch latch, long ms) {
        try {
            latch.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
