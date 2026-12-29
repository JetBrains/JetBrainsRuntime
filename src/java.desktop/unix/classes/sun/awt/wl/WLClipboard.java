/*
 * Copyright 2023, 2026 JetBrains s.r.o.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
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
package sun.awt.wl;

import sun.awt.datatransfer.DataTransferer;
import sun.awt.datatransfer.SunClipboard;
import sun.util.logging.PlatformLogger;

import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.FlavorTable;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

public final class WLClipboard extends SunClipboard {
    private static final PlatformLogger log = PlatformLogger.getLogger("sun.awt.wl.WLClipboard");

    // These are ordered in order of preference, with more standardized spellings first
    private static final List<String> utf8Mimes = Arrays.asList(
            "text/plain;charset=utf-8",
            "UTF8_STRING",
            "text/plain;charset=UTF-8"
    );

    private final WLDataDevice dataDevice;

    // true if this is the "primary selection" clipboard,
    // false otherwise (the regular clipboard).
    private final boolean isPrimary;

    // Latest active data offer to us, containing up-to-date clipboard content,
    // as provided by the Wayland compositor.
    // If null, there's no clipboard data available.
    // Guarded by 'this'.
    private WLDataOffer clipboardDataOfferedToUs;

    // Clipboard data source we are providing to the Wayland compositor.
    // If null, we are not offering any clipboard data at the moment.
    // Guarded by 'this'.
    private WLDataSource ourDataSource;

    // A Transferable that we should provide to the compositor, but can't for now,
    // since we're waiting for a valid serial
    // Guarded by 'this'.
    private Transferable pendingTransferable;

    // Guarded by 'this'.
    private WLInputSerial lastSuccessfulSerial = WLInputSerial.INVALID;

    static {
        flavorTable = DataTransferer.adaptFlavorMap(getDefaultFlavorTable());
    }

    private final static FlavorTable flavorTable;

    public WLClipboard(WLDataDevice dataDevice, String name, boolean isPrimary) {
        super(name);
        this.isPrimary = isPrimary;
        this.dataDevice = dataDevice;

        if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine("Clipboard: Created " + this);
        }
    }

    private int getClipboardSelectionType() {
        if (isPrimary) {
            return WLDataDevice.CLIPBOARD_SELECTION_PRIMARY;
        } else {
            return WLDataDevice.CLIPBOARD_SELECTION_DEFAULT;
        }
    }

    private int getProtocol() {
        if (dataDevice.isProtocolSupported(WLDataDevice.DATA_TRANSFER_PROTOCOL_DATA_CONTROL)) {
            return WLDataDevice.DATA_TRANSFER_PROTOCOL_DATA_CONTROL;
        } else if (isPrimary) {
            return WLDataDevice.DATA_TRANSFER_PROTOCOL_PRIMARY_SELECTION;
        } else {
            return WLDataDevice.DATA_TRANSFER_PROTOCOL_WAYLAND;
        }
    }

    @Override
    public String toString() {
        return String.format("Clipboard: Wayland %s", (isPrimary ? "selection clipboard" : "clipboard"));
    }

    @Override
    public long getID() {
        return isPrimary ? 2 : 1;
    }

    /**
     * Called when we lose ownership of the clipboard.
     */
    @Override
    protected void clearNativeContext() {
        // Unused in the Wayland clipboard as we don't (and can't) keep
        // any references to the native clipboard once we have lost keyboard focus.
        if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine("Clipboard: Lost ownership of our clipboard");
        }
    }

    private WLInputSerial pickSerial() {
        // The server requires "serial number of the event that triggered this request"
        // as a proof of the right to copy data.

        // It is not specified which event's serial number the Wayland server expects here,
        // so the following is a speculation based on experiments.
        // The worst case is that a "wrong" serial will be silently ignored, and our clipboard
        // will be out of sync with the real one that Wayland maintains.
        WLInputSerial serial = WLInputSerial.INVALID;

        if (isPrimary) {
            serial = WLToolkit.getInputState().pointerButtonSerial();
        } else {
            serial = WLToolkit.getInputState().keySerial().freshOrElse(WLToolkit.getInputState().pointerButtonSerial());
        }

        serial = serial.freshOrElse(WLToolkit.getInputState().latestInputSerial());

        synchronized (this) {
            serial = serial.newerOrElse(lastSuccessfulSerial, WLToolkit.getInputState().latestInputSerial());
            if (serial.isNewerThan(lastSuccessfulSerial)) {
                return serial;
            } else {
                return WLInputSerial.INVALID;
            }
        }
    }

    private void doSetWaylandContents(Transferable contents, int protocol, WLInputSerial serial) {
        if (protocol != WLDataDevice.DATA_TRANSFER_PROTOCOL_DATA_CONTROL && !serial.isValid()) {
            return;
        }

        if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine("Clipboard: About to offer new contents using Wayland event serial " + serial + ", protocol " + protocol);
        }

        if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine("Clipboard: Offering new contents (" + contents + ")");
        }

        WLDataSource newOffer = new WLDataSource(dataDevice, protocol, contents) {
            @Override
            protected void handleCancelled() {
                synchronized (WLClipboard.this) {
                    if (ourDataSource == this) {
                        ourDataSource = null;
                        // NOTE: cannot do lostOwnershipNow, because we're on the data source dispatch thread, not on EDT
                        lostOwnershipLater();
                    }
                }

                // This object is not reachable anymore, we can safely destroy it.
                super.handleCancelled();
            }
        };

        synchronized (this) {
            pendingTransferable = null;
            if (serial.isValid()) {
                lastSuccessfulSerial = serial;
            }
            if (ourDataSource != null) {
                ourDataSource.destroy();
            }
            ourDataSource = newOffer;
            dataDevice.setSelection(protocol, getClipboardSelectionType(), newOffer, serial.serial());
        }
    }

    void trySetPendingWaylandContents() {
        int protocol = getProtocol();
        WLInputSerial serial = WLInputSerial.INVALID;
        if (protocol != WLDataDevice.DATA_TRANSFER_PROTOCOL_DATA_CONTROL) {
            serial = pickSerial();
            if (!serial.isValid()) {
                return;
            }
        }

        synchronized (this) {
            if (pendingTransferable == null) {
                return;
            }
            doSetWaylandContents(pendingTransferable, protocol, serial);
        }
    }

    /**
     * Called to make the new clipboard contents known to Wayland.
     *
     * @param contents clipboard's contents.
     */
    @Override
    protected void setContentsNative(Transferable contents) {
        WLDataTransferer wlDataTransferer = (WLDataTransferer) DataTransferer.getInstance();
        long[] formats = wlDataTransferer.getFormatsForTransferableAsArray(contents, flavorTable);

        if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine("Clipboard: New one is available in these integer formats: " + Arrays.toString(formats));
        }
        notifyOfNewFormats(formats);

        if (formats.length == 0) {
            return;
        }

        synchronized (this) {
            pendingTransferable = contents;
        }
        trySetPendingWaylandContents();
    }

    private static final Transferable EMPTY_TRANSFERABLE = new Transferable() {
        private static final DataFlavor[] EMPTY_FLAVORS = new DataFlavor[0];

        @Override
        public DataFlavor[] getTransferDataFlavors() {
            return EMPTY_FLAVORS;
        }

        @Override
        public boolean isDataFlavorSupported(DataFlavor flavor) {
            return false;
        }

        @Override
        public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
            throw new UnsupportedFlavorException(flavor);
        }
    };

    /**
     * Returns the current clipboard contents without holding {@code this} monitor
     * while reading data from Wayland pipes. Native formats are fetched lazily on
     * {@link Transferable#getTransferData(DataFlavor)} while the underlying Wayland
     * offer remains active; once the clipboard selection changes (or is re-offered
     * on focus change without {@code ext-data-control-v1}), uncached flavors fail
     * with {@link IOException} while already cached flavors remain readable.
     */
    @Override
    public Transferable getContents(Object requestor) {
        WLDataOffer offer;
        List<String> mimes;
        synchronized (this) {
            if (contents != null) {
                return contents;
            }
            if (clipboardDataOfferedToUs == null) {
                return EMPTY_TRANSFERABLE;
            }
            offer = clipboardDataOfferedToUs;
            mimes = offer.getMimes();
        }
        if (mimes.isEmpty()) {
            return EMPTY_TRANSFERABLE;
        }
        return new WLClipboardTransferable(offer, mimes);
    }

    private static long[] mimesToFormats(List<String> mimes) {
        if (mimes.isEmpty()) {
            return new long[0];
        }

        WLDataTransferer wlDataTransferer = (WLDataTransferer) DataTransferer.getInstance();
        var formatsSet = new LinkedHashSet<Long>(mimes.size());
        boolean utf8Added = false;
        for (var mime : mimes) {
            if (utf8Mimes.contains(mime)) {
                if (!utf8Added) {
                    for (String utf8Mime : utf8Mimes) {
                        formatsSet.add(wlDataTransferer.getFormatForNativeAsLong(utf8Mime));
                    }
                    utf8Added = true;
                }
            } else {
                formatsSet.add(wlDataTransferer.getFormatForNativeAsLong(mime));
            }
        }

        long[] formats = new long[formatsSet.size()];
        int i = 0;
        for (long format : formatsSet) {
            formats[i++] = format;
        }
        return formats;
    }

    /**
     * Returns zero-length array (not null) if the number of available formats is zero.
     *
     * @throws IllegalStateException if formats could not be retrieved
     */
    @Override
    protected long[] getClipboardFormats() {
        List<String> mimes;
        synchronized (this) {
            if (clipboardDataOfferedToUs == null) {
                return new long[0];
            }

            mimes = clipboardDataOfferedToUs.getMimes();
        }

        return mimesToFormats(mimes);
    }

    /**
     * The clipboard contents in the given numeric format ID.
     *
     * @param format the numeric ID of the format to provide clipboard contents in
     * @return contents in the given numeric format ID
     * @throws IOException when reading from the clipboard file fails
     */
    @Override
    protected byte[] getClipboardData(long format) throws IOException {
        WLDataOffer offer;
        synchronized (this) {
            if (clipboardDataOfferedToUs == null) {
                throw new IOException("No clipboard data available");
            }
            offer = clipboardDataOfferedToUs.ref();
        }
        return receiveAndUnref(offer, format);
    }

    private byte[] getOfferData(WLDataOffer expectedOffer, long format) throws IOException {
        if (expectedOffer == null) {
            throw new IOException("Clipboard contents are no longer available");
        }

        WLDataOffer offer;
        synchronized (this) {
            if (clipboardDataOfferedToUs != expectedOffer) {
                throw new IOException("Clipboard contents are no longer available");
            }
            offer = clipboardDataOfferedToUs.ref();
        }
        return receiveAndUnref(offer, format);
    }

    private static byte[] receiveAndUnref(WLDataOffer offer, long format) throws IOException {
        try {
            return receiveOfferData(offer, format);
        } finally {
            offer.unref();
        }
    }

    private static byte[] receiveOfferData(WLDataOffer offer, long format) throws IOException {
        final WLDataTransferer wlDataTransferer = (WLDataTransferer) DataTransferer.getInstance();
        boolean isUtf8Format = false;
        for (String utf8Mime : utf8Mimes) {
            if (wlDataTransferer.getFormatForNativeAsLong(utf8Mime) == format) {
                isUtf8Format = true;
                break;
            }
        }

        // Iterate over all mime types, since the mapping between mime types and java formats might not be 1:1
        List<String> suitableMimes = new ArrayList<>();
        for (String mime : offer.getMimes()) {
            long curFormat = wlDataTransferer.getFormatForNativeAsLong(mime);
            boolean isUtf8String = isUtf8Format && utf8Mimes.contains(mime);
            if (curFormat == format || isUtf8String) {
                suitableMimes.add(mime);
            }
        }

        if (suitableMimes.isEmpty()) {
            throw new IOException("No appropriate mime type found for WLClipboard with format = " + format);
        }

        if (isUtf8Format) {
            // Prefer certain, more standardized spellings of "a UTF-8 string" over others
            // This is a workaround for several issues (JBR-8912, JBR-10230)
            for (String utf8Mime : utf8Mimes) {
                if (suitableMimes.contains(utf8Mime)) {
                    return offer.receiveData(utf8Mime);
                }
            }
        }

        return offer.receiveData(suitableMimes.getFirst());
    }

    private final class WLClipboardTransferable implements Transferable {
        private final WeakReference<WLDataOffer> offerRef;
        private final Map<DataFlavor, Long> flavorsToFormat;
        private final DataFlavor[] flavors;
        // Maps native format ID to a per-format fetch/cache slot. Guarded by 'cachedData'.
        private final Map<Long, FormatSlot> cachedData = new HashMap<>();

        private static final class FormatSlot {
            // Either byte[] or IOException once fetched. Guarded by 'this'.
            Object data;
        }

        WLClipboardTransferable(WLDataOffer offer, List<String> mimes) {
            this.offerRef = new WeakReference<>(offer);
            long[] formats = mimesToFormats(mimes);
            this.flavorsToFormat = DataTransferer.getInstance()
                    .getFlavorsForFormats(formats, SunClipboard.getDefaultFlavorTable());
            this.flavors = DataTransferer.setToSortedDataFlavorArray(flavorsToFormat.keySet());
        }

        @Override
        public DataFlavor[] getTransferDataFlavors() {
            return flavors.clone();
        }

        @Override
        public boolean isDataFlavorSupported(DataFlavor flavor) {
            return flavor != null && flavorsToFormat.containsKey(flavor);
        }

        @Override
        public Object getTransferData(DataFlavor flavor)
                throws UnsupportedFlavorException, IOException {
            if (flavor == null) {
                throw new UnsupportedFlavorException(null);
            }
            Long format = flavorsToFormat.get(flavor);
            if (format == null) {
                throw new UnsupportedFlavorException(flavor);
            }

            FormatSlot slot;
            synchronized (cachedData) {
                slot = cachedData.computeIfAbsent(format, k -> new FormatSlot());
            }

            Object data;
            synchronized (slot) {
                if (slot.data == null) {
                    try {
                        slot.data = getOfferData(offerRef.get(), format);
                    } catch (IOException e) {
                        slot.data = e;
                    }
                }
                data = slot.data;
            }

            if (data instanceof IOException ioe) {
                throw new IOException("Exception fetching data: ", ioe);
            }
            return DataTransferer.getInstance().translateBytes((byte[]) data, flavor, format, this);
        }
    }

    @Override
    protected void registerClipboardViewerChecked() {
        // TODO: is there any need to do more here?
        if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine("Unimplemented");
        }
    }

    @Override
    protected void unregisterClipboardViewerChecked() {
        if (log.isLoggable(PlatformLogger.Level.FINE)) {
            log.fine("Unimplemented");
        }
    }

    private void notifyOfNewFormats(long[] formats) {
        if (areFlavorListenersRegistered()) {
            checkChange(formats);
        }
    }

    void handleClipboardOffer(WLDataOffer offer /* nullable */) {
        synchronized (this) {
            if (ourDataSource == null) {
                // probably not needed, the data_source.cancelled handler already calls lostOwnershipLater
                // still, there's no harm in doing this
                lostOwnershipNow();
            }

            if (clipboardDataOfferedToUs != null) {
                clipboardDataOfferedToUs.unref();
            }
            clipboardDataOfferedToUs = offer;
        }
    }
}
