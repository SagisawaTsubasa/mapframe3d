package dev.mapframe3d.client;

import java.util.BitSet;

final class Outline {
    static final byte EMPTY = 0, SOLID = 1, DETAIL = 2;
    private Outline() {}

    // X is the low nibble, followed by Z and then relative Y. Keep borders for neighbor changes.
    static BitSet extract(byte[] cells) {
        BitSet bits = new BitSet(cells.length);
        for (int i = 0; i < cells.length; i++) {
            if (cells[i] == EMPTY) continue;
            if (cells[i] == DETAIL || (i & 15) == 0 || (i & 15) == 15 || (i & 240) == 0 || (i & 240) == 240
                || i < 256 || i + 256 >= cells.length || cells[i-1] != SOLID || cells[i+1] != SOLID
                || cells[i-16] != SOLID || cells[i+16] != SOLID || cells[i-256] != SOLID || cells[i+256] != SOLID)
                bits.set(i);
        }
        return bits;
    }
}
