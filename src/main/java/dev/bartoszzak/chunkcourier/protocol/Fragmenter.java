package dev.bartoszzak.chunkcourier.protocol;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits an upload blob into fragments that fit under the serverbound custom
 * payload cap (32,767 bytes total packet payload), and computes fragment
 * counts. Pure functions; unit-tested without Minecraft classes.
 */
public final class Fragmenter {
    private Fragmenter() {
    }

    /** Max data bytes per fragment. Leaves headroom for channel id + fields under 32767. */
    public static final int FRAGMENT_SIZE = 30_000;

    public static int fragmentCount(int totalBytes, int fragmentSize) {
        if (totalBytes < 0 || fragmentSize <= 0) {
            throw new IllegalArgumentException("totalBytes=" + totalBytes + " fragmentSize=" + fragmentSize);
        }
        if (totalBytes == 0) {
            return 1; // a zero-length blob still needs one (empty) fragment so UploadBegin/fragments pair up
        }
        return (totalBytes + fragmentSize - 1) / fragmentSize;
    }

    public static List<byte[]> split(byte[] data, int fragmentSize) {
        int count = fragmentCount(data.length, fragmentSize);
        List<byte[]> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int from = i * fragmentSize;
            int to = Math.min(data.length, from + fragmentSize);
            byte[] frag = new byte[to - from];
            System.arraycopy(data, from, frag, 0, frag.length);
            out.add(frag);
        }
        return out;
    }
}
