/*  Copyright (C) 2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.realme;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Codec for the TouchGUI protocol.
 *
 * <p>Short command: {@code [command][key][payload...]}.</p>
 *
 * <p>Extended frame: {@code DA AD DA AD | version(1) | length(2, LE) |
 * command(2, LE) | sequence(2, LE) | payload | crc16(2, LE)}, where
 * {@code length = payload.length + 11}. When sent over BLE, every write starts
 * with {@link TouchGuiConstants#EXTENDED_CHUNK_PREFIX} (0x33) followed by a
 * chunk of the frame. When received, the 0x33 prefix is stripped from each
 * notification and the chunks are concatenated again.</p>
 */
public final class TouchGuiPacket {
    /** Maximum size of a single BLE write, matching the TouchGUI SDK. */
    public static final int DEFAULT_WRITE_SIZE = 20;

    private TouchGuiPacket() {
    }

    public static byte[] shortCommand(final byte command, final byte key, final byte... payload) {
        final byte[] out = new byte[2 + payload.length];
        out[0] = command;
        out[1] = key;
        System.arraycopy(payload, 0, out, 2, payload.length);
        return out;
    }

    /**
     * Builds the first chunk of a command that the vendor SDK sends through
     * {@code com.touchgui.sdk.k0.e.a}: {@code [cmd][key][chunkCount][chunkIndex][data...]}
     * with 16 data bytes per BLE write. Small payloads (such as incoming calls)
     * fit in a single chunk.
     */
    public static byte[] chunkedShortCommand(final byte command, final byte key,
                                             final byte[] payload, final int writeSize) {
        final int chunkSize = Math.max(1, writeSize - 4);
        final int chunkCount = Math.max(1, (payload.length + chunkSize - 1) / chunkSize);
        final int dataLength = Math.min(chunkSize, payload.length);
        final byte[] out = new byte[4 + dataLength];
        out[0] = command;
        out[1] = key;
        out[2] = (byte) chunkCount;
        out[3] = 1; // first (and, for short payloads, only) chunk
        System.arraycopy(payload, 0, out, 4, dataLength);
        return out;
    }

    /**
     * Some TouchGUI commands are always sent inside a fixed 20 byte frame
     * ({@code [cmd][key][18 payload bytes]}), even when they carry no payload.
     * The vendor SDK allocates an 18 byte buffer for them, see
     * {@code com.touchgui.sdk.k0.e.c#f()}.
     */
    public static byte[] paddedShortCommand(final byte command, final byte key, final byte... payload) {
        final byte[] out = new byte[DEFAULT_WRITE_SIZE];
        out[0] = command;
        out[1] = key;
        System.arraycopy(payload, 0, out, 2, Math.min(payload.length, DEFAULT_WRITE_SIZE - 2));
        return out;
    }

    /**
     * 16 bit CRC used by TouchGUI, exact port of the vendor SDK implementation.
     */
    public static int crc16(final byte[] data, final int length) {
        int crc = 0xFFFF;
        for (int i = 0; i < length; i++) {
            final int i4 = (((crc << 8) | (crc >>> 8)) & 0xFFFF) ^ (data[i] & 0xFF);
            final int i5 = i4 ^ ((i4 & 0xFF) >> 4);
            final int i6 = i5 ^ ((i5 << 12) & 0xFFFF);
            crc = i6 ^ (((i6 & 0xFF) << 5) & 0xFFFF);
        }
        return crc & 0xFFFF;
    }

    /**
     * Builds an extended frame, without the per-write 0x33 prefix and without
     * splitting it into chunks.
     */
    public static byte[] buildExtendedFrame(final short command, final int sequence, final byte[] payload) {
        final ByteBuffer buffer = ByteBuffer.allocate(11 + payload.length + 2);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        buffer.put(TouchGuiConstants.EXTENDED_MAGIC);
        buffer.put((byte) TouchGuiConstants.EXTENDED_VERSION);
        buffer.putShort((short) (payload.length + 11));
        buffer.putShort(command);
        buffer.putShort((short) sequence);
        buffer.put(payload);
        buffer.putShort((short) crc16(buffer.array(), buffer.position()));
        return buffer.array();
    }

    /**
     * Builds an extended frame and splits it into BLE write payloads. Each
     * returned array starts with 0x33 and its total length is at most
     * {@code writeSize}. The vendor SDK uses 20 byte writes.
     */
    public static List<byte[]> chunkExtendedFrame(final short command, final int sequence,
                                                  final byte[] payload, final int writeSize) {
        final byte[] frame = buildExtendedFrame(command, sequence, payload);
        final int frameChunkSize = Math.max(1, writeSize - 1);
        final List<byte[]> chunks = new ArrayList<>((frame.length / frameChunkSize) + 1);
        int offset = 0;
        while (offset < frame.length) {
            final int length = Math.min(frameChunkSize, frame.length - offset);
            final byte[] chunk = new byte[length + 1];
            chunk[0] = TouchGuiConstants.EXTENDED_CHUNK_PREFIX;
            System.arraycopy(frame, offset, chunk, 1, length);
            chunks.add(chunk);
            offset += length;
        }
        return chunks;
    }

    /**
     * Incrementally reassembles extended frames from the notify characteristic.
     * Short command responses are returned immediately as-is.
     */
    public static final class Reassembler {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private int expectedLength = -1;

        public synchronized Incoming add(final byte[] value) {
            if (value == null || value.length == 0) {
                return null;
            }

            if (value[0] != TouchGuiConstants.EXTENDED_CHUNK_PREFIX) {
                // Short command response: [command][key][payload...]
                if (value.length < 2) {
                    return null;
                }
                return new Incoming(value[0] & 0xFF, value[1] & 0xFF,
                        Arrays.copyOfRange(value, 2, value.length), false);
            }

            // Extended frame chunk: skip the leading 0x33
            buffer.write(value, 1, value.length - 1);
            final byte[] current = buffer.toByteArray();

            if (expectedLength < 0 && current.length >= 7) {
                // magic(4) + version(1) + length(2, LE); total includes the CRC
                expectedLength = ((current[5] & 0xFF) | ((current[6] & 0xFF) << 8)) + 2;
            }

            if (expectedLength > 0 && current.length >= expectedLength) {
                final byte[] frame = Arrays.copyOf(current, expectedLength);
                reset();
                return parseExtendedFrame(frame);
            }

            return null;
        }

        public synchronized void reset() {
            buffer.reset();
            expectedLength = -1;
        }

        private static Incoming parseExtendedFrame(final byte[] frame) {
            if (frame.length < 13) {
                return null;
            }
            for (int i = 0; i < TouchGuiConstants.EXTENDED_MAGIC.length; i++) {
                if (frame[i] != TouchGuiConstants.EXTENDED_MAGIC[i]) {
                    return null;
                }
            }

            final int command = (frame[7] & 0xFF) | ((frame[8] & 0xFF) << 8);
            final int sequence = (frame[9] & 0xFF) | ((frame[10] & 0xFF) << 8);
            final int storedCrc = (frame[frame.length - 2] & 0xFF) | ((frame[frame.length - 1] & 0xFF) << 8);
            final int calculatedCrc = crc16(frame, frame.length - 2);
            if (storedCrc != calculatedCrc) {
                return null;
            }

            final byte[] payload = Arrays.copyOfRange(frame, 11, frame.length - 2);
            return new Incoming(command, -1, payload, true, sequence);
        }
    }

    public static final class Incoming {
        public final int command;
        /** Key for short commands, -1 for extended frames. */
        public final int key;
        public final byte[] payload;
        public final boolean extended;
        public final int sequence;

        public Incoming(final int command, final int key, final byte[] payload, final boolean extended) {
            this(command, key, payload, extended, -1);
        }

        public Incoming(final int command, final int key, final byte[] payload,
                        final boolean extended, final int sequence) {
            this.command = command;
            this.key = key;
            this.payload = payload;
            this.extended = extended;
            this.sequence = sequence;
        }

        @Override
        public String toString() {
            return "Incoming{command=" + command + ", key=" + key
                    + ", extended=" + extended + ", payloadLength=" + payload.length + '}';
        }
    }
}
