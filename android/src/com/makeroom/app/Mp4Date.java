package com.makeroom.app;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** MediaMuxer stamps every file with the current time. Put the capture time back, so a
 *  smaller copy stays on the right day in the gallery. */
final class Mp4Date {
    private static final long EPOCH_1904 = 2082844800L;

    static void set(File file, long millis) throws IOException {
        if (millis <= 0) return;
        try (RandomAccessFile f = new RandomAccessFile(file, "rw")) {
            walk(f, 0, f.length(), millis / 1000 + EPOCH_1904);
        }
    }

    private static void walk(RandomAccessFile f, long at, long end, long seconds) throws IOException {
        while (at + 8 <= end) {
            f.seek(at);
            long size = f.readInt() & 0xffffffffL;
            int type = f.readInt();
            long body = at + 8;
            if (size == 1) {
                size = f.readLong();
                body += 8;
            } else if (size == 0) size = end - at;
            if (size < body - at || at + size > end) return;
            switch (type) {
                case 0x6d6f6f76: // moov
                case 0x7472616b: // trak
                case 0x6d646961: // mdia
                    walk(f, body, at + size, seconds);
                    break;
                case 0x6d766864: // mvhd
                case 0x746b6864: // tkhd
                case 0x6d646864: // mdhd
                    f.seek(body);
                    boolean wide = f.read() == 1;
                    f.seek(body + 4);
                    for (int i = 0; i < 2; i++) if (wide) f.writeLong(seconds); else f.writeInt((int) seconds);
                    break;
                default:
            }
            at += size;
        }
    }
}
