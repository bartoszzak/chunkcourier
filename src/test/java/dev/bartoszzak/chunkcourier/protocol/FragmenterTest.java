package dev.bartoszzak.chunkcourier.protocol;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FragmenterTest {
    private static byte[] randomBytes(Random rng, int len) {
        byte[] b = new byte[len];
        rng.nextBytes(b);
        return b;
    }

    @Test
    void fragmentCountMatchesSplit() {
        Random rng = new Random(42);
        int[] sizes = {0, 1, 2, Fragmenter.FRAGMENT_SIZE - 1, Fragmenter.FRAGMENT_SIZE,
                Fragmenter.FRAGMENT_SIZE + 1, 3 * Fragmenter.FRAGMENT_SIZE, 3 * Fragmenter.FRAGMENT_SIZE + 17,
                1 << 20};
        for (int size : sizes) {
            byte[] data = randomBytes(rng, size);
            List<byte[]> frags = Fragmenter.split(data, Fragmenter.FRAGMENT_SIZE);
            assertEquals(Fragmenter.fragmentCount(size, Fragmenter.FRAGMENT_SIZE), frags.size(), "size=" + size);
            int total = frags.stream().mapToInt(f -> f.length).sum();
            assertEquals(size, total);
        }
    }

    @Test
    void rejectsNonsenseArguments() {
        assertThrows(IllegalArgumentException.class, () -> Fragmenter.fragmentCount(-1, 100));
        assertThrows(IllegalArgumentException.class, () -> Fragmenter.fragmentCount(100, 0));
    }

    @Test
    void roundtripInOrder() {
        Random rng = new Random(7);
        for (int size : new int[]{0, 1, 12345, Fragmenter.FRAGMENT_SIZE, 2 * Fragmenter.FRAGMENT_SIZE + 999}) {
            byte[] data = randomBytes(rng, size);
            List<byte[]> frags = Fragmenter.split(data, Fragmenter.FRAGMENT_SIZE);
            Reassembler.Result res = Reassembler.begin(1L, frags.size(), size, Reassembler.sha256(data), 4 << 20);
            assertTrue(res.isOk(), res.error());
            Reassembler r = res.reassembler();
            for (int i = 0; i < frags.size(); i++) {
                Reassembler.State st = r.accept(i, frags.get(i));
                if (i < frags.size() - 1) {
                    assertEquals(Reassembler.State.RECEIVING, st);
                }
            }
            assertEquals(Reassembler.State.COMPLETE, r.state());
            assertArrayEquals(data, r.takeData());
        }
    }

    @Test
    void roundtripOutOfOrder() {
        Random rng = new Random(11);
        byte[] data = randomBytes(rng, 5 * Fragmenter.FRAGMENT_SIZE + 3);
        List<byte[]> frags = Fragmenter.split(data, Fragmenter.FRAGMENT_SIZE);
        Reassembler r = Reassembler.begin(2L, frags.size(), data.length, Reassembler.sha256(data), 4 << 20).reassembler();
        int[] order = {5, 0, 3, 1, 4, 2};
        for (int idx : order) {
            r.accept(idx, frags.get(idx));
        }
        assertEquals(Reassembler.State.COMPLETE, r.state());
        assertArrayEquals(data, r.takeData());
    }

    @Test
    void duplicateFragmentFails() {
        byte[] data = randomBytes(new Random(1), 2 * Fragmenter.FRAGMENT_SIZE);
        List<byte[]> frags = Fragmenter.split(data, Fragmenter.FRAGMENT_SIZE);
        Reassembler r = Reassembler.begin(3L, frags.size(), data.length, Reassembler.sha256(data), 4 << 20).reassembler();
        r.accept(0, frags.get(0));
        assertEquals(Reassembler.State.FAILED, r.accept(0, frags.get(0)));
        assertTrue(r.failureReason().contains("duplicate"));
    }

    @Test
    void wrongHashFails() {
        byte[] data = randomBytes(new Random(2), 100);
        byte[] badHash = Reassembler.sha256(new byte[]{1, 2, 3});
        Reassembler r = Reassembler.begin(4L, 1, data.length, badHash, 4 << 20).reassembler();
        assertEquals(Reassembler.State.FAILED, r.accept(0, data));
        assertTrue(r.failureReason().contains("hash"));
    }

    @Test
    void oversizedDeclarationRejected() {
        Reassembler.Result res = Reassembler.begin(5L, 1000, 100 << 20, new byte[32], 4 << 20);
        assertFalse(res.isOk());
        assertNotNull(res.error());
    }

    @Test
    void fragmentCountMismatchRejected() {
        Reassembler.Result res = Reassembler.begin(6L, 3, 100, new byte[32], 4 << 20);
        assertFalse(res.isOk());
        assertTrue(res.error().contains("totalFragments"));
    }

    @Test
    void badHashLengthRejected() {
        assertFalse(Reassembler.begin(7L, 1, 100, new byte[31], 4 << 20).isOk());
        assertFalse(Reassembler.begin(8L, 1, 100, null, 4 << 20).isOk());
    }

    @Test
    void wrongFragmentSizeFails() {
        byte[] data = randomBytes(new Random(3), Fragmenter.FRAGMENT_SIZE + 10);
        List<byte[]> frags = Fragmenter.split(data, Fragmenter.FRAGMENT_SIZE);
        Reassembler r = Reassembler.begin(9L, frags.size(), data.length, Reassembler.sha256(data), 4 << 20).reassembler();
        assertEquals(Reassembler.State.FAILED, r.accept(0, new byte[5]));
    }

    @Test
    void outOfRangeIndexFails() {
        byte[] data = randomBytes(new Random(4), 10);
        Reassembler r = Reassembler.begin(10L, 1, data.length, Reassembler.sha256(data), 4 << 20).reassembler();
        assertEquals(Reassembler.State.FAILED, r.accept(1, data));
        assertEquals(Reassembler.State.FAILED, r.accept(-1, data));
    }

    @Test
    void takeDataBeforeCompleteThrows() {
        byte[] data = randomBytes(new Random(5), 10);
        Reassembler r = Reassembler.begin(11L, 1, data.length, Reassembler.sha256(data), 4 << 20).reassembler();
        assertThrows(IllegalStateException.class, r::takeData);
    }

    @Test
    void zeroLengthBlobRoundtrip() {
        byte[] data = new byte[0];
        List<byte[]> frags = Fragmenter.split(data, Fragmenter.FRAGMENT_SIZE);
        assertEquals(1, frags.size());
        Reassembler r = Reassembler.begin(12L, 1, 0, Reassembler.sha256(data), 4 << 20).reassembler();
        assertEquals(Reassembler.State.COMPLETE, r.accept(0, new byte[0]));
        assertArrayEquals(data, r.takeData());
        assertNull(Reassembler.begin(13L, 0, 0, Reassembler.sha256(data), 4 << 20).reassembler());
    }
}
