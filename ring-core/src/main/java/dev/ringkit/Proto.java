package dev.ringkit;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Just enough protobuf to speak Google's check-in and MCS protocols, without a protobuf dependency. */
final class Proto {
    private Proto() {
    }

    /** Builds one message. Fields are written in the order they are added. */
    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Writer varint(int field, long value) {
            key(field, 0);
            writeVarint(out, value);
            return this;
        }

        Writer bool(int field, boolean value) {
            return varint(field, value ? 1 : 0);
        }

        Writer fixed64(int field, long value) {
            key(field, 1);
            for (int i = 0; i < 8; i++) out.write((int) (value >>> (8 * i)) & 0xFF);
            return this;
        }

        Writer string(int field, String value) {
            return bytes(field, value.getBytes(StandardCharsets.UTF_8));
        }

        Writer bytes(int field, byte[] value) {
            key(field, 2);
            writeVarint(out, value.length);
            out.write(value, 0, value.length);
            return this;
        }

        Writer message(int field, Writer value) {
            return bytes(field, value.toByteArray());
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }

        private void key(int field, int wireType) {
            writeVarint(out, ((long) field << 3) | wireType);
        }
    }

    /** One decoded field: its number, wire type and value (a long for varint/fixed, bytes for length-delimited). */
    static final class Field {
        final int number, wireType;
        final long number64;
        final byte[] data;

        Field(int number, int wireType, long number64, byte[] data) {
            this.number = number;
            this.wireType = wireType;
            this.number64 = number64;
            this.data = data;
        }

        String string() {
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    static List<Field> parse(byte[] message) {
        List<Field> fields = new ArrayList<>();
        int[] pos = {0};
        while (pos[0] < message.length) {
            long key = readVarint(message, pos);
            int number = (int) (key >>> 3), type = (int) (key & 7);
            switch (type) {
                case 0:
                    fields.add(new Field(number, type, readVarint(message, pos), null));
                    break;
                case 1: {
                    long v = 0;
                    for (int i = 0; i < 8; i++) v |= (message[pos[0] + i] & 0xFFL) << (8 * i);
                    pos[0] += 8;
                    fields.add(new Field(number, type, v, null));
                    break;
                }
                case 2: {
                    int len = (int) readVarint(message, pos);
                    byte[] data = new byte[len];
                    System.arraycopy(message, pos[0], data, 0, len);
                    pos[0] += len;
                    fields.add(new Field(number, type, 0, data));
                    break;
                }
                case 5: {
                    long v = 0;
                    for (int i = 0; i < 4; i++) v |= (message[pos[0] + i] & 0xFFL) << (8 * i);
                    pos[0] += 4;
                    fields.add(new Field(number, type, v, null));
                    break;
                }
                default:
                    throw new IllegalArgumentException("unsupported wire type " + type);
            }
        }
        return fields;
    }

    static Field first(List<Field> fields, int number) {
        for (Field f : fields) if (f.number == number) return f;
        return null;
    }

    static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }

    static long readVarint(byte[] data, int[] pos) {
        long result = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            byte b = data[pos[0]++];
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
        }
        throw new IllegalArgumentException("varint too long");
    }

    /** Reads a varint from a stream; -1 at end of stream before any byte. */
    static long readVarint(InputStream in) throws IOException {
        long result = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = in.read();
            if (b < 0) {
                if (shift == 0) return -1;
                throw new IOException("stream ended inside a varint");
            }
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
        }
        throw new IOException("varint too long");
    }
}
