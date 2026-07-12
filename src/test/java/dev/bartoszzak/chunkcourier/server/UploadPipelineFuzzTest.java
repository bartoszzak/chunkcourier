package dev.bartoszzak.chunkcourier.server;

import dev.bartoszzak.chunkcourier.protocol.Compression;
import dev.bartoszzak.chunkcourier.protocol.Fragmenter;
import dev.bartoszzak.chunkcourier.protocol.Reassembler;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Fuzz suite over the server-side upload pipeline: hostile input must be
 * *rejected*, never thrown through. Seeded, so a
 * failure reproduces. Each stage is fuzzed at its own boundary exactly as the
 * DelegationManager drives it: reassembly → inflate → NBT parse → structural
 * validation → rebuild.
 */
class UploadPipelineFuzzTest {
    private static final long FUZZ_SEED = 20260712L;
    private static final int DATA_VERSION = 3955;
    private static final int MIN_SECTION_Y = -4;
    private static final int SECTION_COUNT = 24;

    // ------------------------------------------------------------ tag-level fuzz

    @Test
    void mutatedChunkTagsNeverThrow() {
        Random rng = new Random(FUZZ_SEED);
        for (int i = 0; i < 400; i++) {
            CompoundTag tag = validChunk(rng);
            int mutations = 1 + rng.nextInt(5);
            for (int m = 0; m < mutations; m++) {
                mutate(tag, rng);
            }
            String error;
            try {
                error = UploadValidator.structuralError(tag, 3, -7, MIN_SECTION_Y, SECTION_COUNT, DATA_VERSION);
            } catch (RuntimeException e) {
                throw new AssertionError("structuralError threw on iteration " + i, e);
            }
            if (error == null) {
                // surviving mutants must also survive the rebuild, and the rebuilt
                // tag must still validate (idempotence of the whitelist)
                CompoundTag rebuilt;
                try {
                    rebuilt = UploadValidator.rebuild(tag, MIN_SECTION_Y);
                } catch (RuntimeException e) {
                    throw new AssertionError("rebuild threw on iteration " + i, e);
                }
                assertNull(UploadValidator.structuralError(rebuilt, 3, -7, MIN_SECTION_Y,
                        SECTION_COUNT, DATA_VERSION), "rebuilt tag failed re-validation on iteration " + i);
            }
        }
    }

    @Test
    void deeplyNestedTagRejectedNotStackOverflowed() {
        CompoundTag root = validChunk(new Random(1));
        CompoundTag cursor = new CompoundTag();
        root.put("nest", cursor);
        for (int i = 0; i < 400; i++) {
            CompoundTag next = new CompoundTag();
            cursor.put("n", next);
            cursor = next;
        }
        // unknown top-level keys are irrelevant to structural checks and are
        // dropped by the rebuild — but nothing may throw
        assertNull(UploadValidator.structuralError(root, 3, -7, MIN_SECTION_Y, SECTION_COUNT, DATA_VERSION));
        UploadValidator.rebuild(root, MIN_SECTION_Y);
    }

    // ------------------------------------------------------------ binary-level fuzz

    @Test
    void bitFlippedNbtParsesOrFailsCleanly() throws IOException {
        Random rng = new Random(FUZZ_SEED + 1);
        CompoundTag chunk = validChunk(rng);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.write(chunk, new DataOutputStream(bytes));
        byte[] clean = bytes.toByteArray();

        for (int i = 0; i < 300; i++) {
            byte[] corrupted = clean.clone();
            int flips = 1 + rng.nextInt(16);
            for (int f = 0; f < flips; f++) {
                int at = rng.nextInt(corrupted.length);
                corrupted[at] ^= (byte) (1 << rng.nextInt(8));
            }
            try {
                CompoundTag parsed = NbtIo.read(new DataInputStream(new ByteArrayInputStream(corrupted)),
                        NbtAccounter.create(16 * 1024 * 1024));
                // parsed garbage must then be rejected or survive validation without throwing
                UploadValidator.structuralError(parsed, 3, -7, MIN_SECTION_Y, SECTION_COUNT, DATA_VERSION);
            } catch (Exception expected) {
                // any Exception is the contract (the manager catches Exception);
                // an Error (OOM, stack overflow) would escape this catch and fail
            }
        }
    }

    @Test
    void truncatedNbtFailsCleanly() throws IOException {
        CompoundTag chunk = validChunk(new Random(2));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.write(chunk, new DataOutputStream(bytes));
        byte[] clean = bytes.toByteArray();
        Random rng = new Random(FUZZ_SEED + 2);
        for (int i = 0; i < 100; i++) {
            int cut = rng.nextInt(clean.length);
            byte[] truncated = new byte[cut];
            System.arraycopy(clean, 0, truncated, 0, cut);
            try {
                NbtIo.read(new DataInputStream(new ByteArrayInputStream(truncated)),
                        NbtAccounter.create(16 * 1024 * 1024));
            } catch (Exception expected) {
                // clean failure is the contract
            }
        }
    }

    // ------------------------------------------------------------ transport-level fuzz

    @Test
    void hostileReassemblySequencesNeverThrow() {
        Random rng = new Random(FUZZ_SEED + 3);
        for (int i = 0; i < 300; i++) {
            int size = rng.nextInt(200_000);
            byte[] blob = new byte[size];
            rng.nextBytes(blob);
            byte[] hash = rng.nextInt(4) == 0 ? Reassembler.sha256(new byte[]{1}) : Reassembler.sha256(blob);
            int declaredFragments = rng.nextInt(3) == 0
                    ? rng.nextInt(20)
                    : Fragmenter.fragmentCount(size, Fragmenter.FRAGMENT_SIZE);
            Reassembler.Result begin = Reassembler.begin(i, declaredFragments, size, hash, 4 << 20);
            if (!begin.isOk()) {
                continue;
            }
            Reassembler reassembler = begin.reassembler();
            List<byte[]> fragments = Fragmenter.split(blob, Fragmenter.FRAGMENT_SIZE);
            for (int f = 0; f < fragments.size() && reassembler.state() == Reassembler.State.RECEIVING; f++) {
                int index = rng.nextInt(6) == 0 ? rng.nextInt(fragments.size() + 2) - 1 : f;
                byte[] payload = fragments.get(Math.floorMod(index, fragments.size()) == index && index >= 0
                        ? index : f);
                if (rng.nextInt(8) == 0) {
                    payload = new byte[rng.nextInt(40_000)];
                }
                reassembler.accept(index, payload); // must never throw, whatever we feed it
            }
            if (reassembler.state() == Reassembler.State.COMPLETE) {
                assertArrayEquals(blob, reassembler.takeData());
            }
        }
    }

    @Test
    void randomBytesThroughInflateNeverThrow() {
        Random rng = new Random(FUZZ_SEED + 4);
        for (int i = 0; i < 200; i++) {
            byte[] junk = new byte[rng.nextInt(50_000)];
            rng.nextBytes(junk);
            Compression.inflate(junk, rng.nextInt(1 << 20)); // result may be error; must not throw
        }
        // a valid stream with a lying declared size must error, not throw
        byte[] real = new byte[10_000];
        new Random(3).nextBytes(real);
        byte[] deflated = Compression.deflate(real);
        if (Compression.inflate(deflated, real.length - 1).isOk()) {
            fail("undersized declaration accepted");
        }
        if (Compression.inflate(deflated, real.length + 1).isOk()) {
            fail("oversized declaration accepted");
        }
        assertArrayEquals(real, Compression.inflate(deflated, real.length).data());
    }

    // ------------------------------------------------------------ helpers

    /** A valid chunk with a random but well-formed shape. */
    private static CompoundTag validChunk(Random rng) {
        CompoundTag chunk = new CompoundTag();
        chunk.putInt("DataVersion", DATA_VERSION);
        chunk.putInt("xPos", 3);
        chunk.putInt("yPos", MIN_SECTION_Y);
        chunk.putInt("zPos", -7);
        chunk.putString("Status", "minecraft:features");
        ListTag sections = new ListTag();
        int count = 1 + rng.nextInt(6);
        for (int i = 0; i < count; i++) {
            sections.add(section((byte) (MIN_SECTION_Y + i), 1 + rng.nextInt(6), 1 + rng.nextInt(3)));
        }
        chunk.put("sections", sections);
        return chunk;
    }

    private static CompoundTag section(byte y, int statePaletteSize, int biomePaletteSize) {
        CompoundTag section = new CompoundTag();
        section.putByte("Y", y);
        ListTag statePalette = new ListTag();
        for (int i = 0; i < statePaletteSize; i++) {
            CompoundTag entry = new CompoundTag();
            entry.putString("Name", i == 0 ? "minecraft:stone" : "minecraft:block_" + i);
            statePalette.add(entry);
        }
        CompoundTag blockStates = new CompoundTag();
        blockStates.put("palette", statePalette);
        if (statePaletteSize > 1) {
            blockStates.put("data", new LongArrayTag(new long[words(4096, statePaletteSize, 4)]));
        }
        section.put("block_states", blockStates);
        ListTag biomePalette = new ListTag();
        for (int i = 0; i < biomePaletteSize; i++) {
            biomePalette.add(StringTag.valueOf(i == 0 ? "minecraft:plains" : "minecraft:b" + i));
        }
        CompoundTag biomes = new CompoundTag();
        biomes.put("palette", biomePalette);
        if (biomePaletteSize > 1) {
            biomes.put("data", new LongArrayTag(new long[words(64, biomePaletteSize, 1)]));
        }
        section.put("biomes", biomes);
        return section;
    }

    private static int words(int entries, int paletteSize, int minBits) {
        int bits = Math.max(minBits, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
        return (entries + (64 / bits) - 1) / (64 / bits);
    }

    /** Applies one random structural mutation somewhere in the tree. */
    private static void mutate(CompoundTag root, Random rng) {
        List<Object[]> slots = new ArrayList<>(); // [container, key/index]
        collectSlots(root, slots);
        if (slots.isEmpty()) {
            return;
        }
        Object[] slot = slots.get(rng.nextInt(slots.size()));
        Tag replacement = randomTag(rng);
        if (slot[0] instanceof CompoundTag parent) {
            String key = (String) slot[1];
            switch (rng.nextInt(3)) {
                case 0 -> parent.remove(key);
                case 1 -> parent.put(key, replacement);
                case 2 -> parent.put(key + "_x", replacement);
            }
        } else if (slot[0] instanceof ListTag parent) {
            int index = (Integer) slot[1];
            if (index < parent.size()) {
                if (rng.nextBoolean()) {
                    parent.remove(index);
                } else {
                    // lists are heterogeneous since 1.21.5: cross-type in-list
                    // corruption is directly expressible
                    parent.set(index, replacement);
                }
            }
        }
    }

    private static void collectSlots(Tag tag, List<Object[]> out) {
        if (tag instanceof CompoundTag compound) {
            for (String key : List.copyOf(compound.keySet())) {
                out.add(new Object[]{compound, key});
                collectSlots(compound.get(key), out);
            }
        } else if (tag instanceof ListTag list) {
            for (int i = 0; i < list.size(); i++) {
                out.add(new Object[]{list, i});
                collectSlots(list.get(i), out);
            }
        }
    }

    private static Tag randomTag(Random rng) {
        return switch (rng.nextInt(10)) {
            case 0 -> IntTag.valueOf(rng.nextInt());
            case 1 -> LongTag.valueOf(rng.nextLong());
            case 2 -> ByteTag.valueOf((byte) rng.nextInt());
            case 3 -> DoubleTag.valueOf(rng.nextDouble());
            case 4 -> StringTag.valueOf("fuzz" + rng.nextInt(100));
            case 5 -> new ByteArrayTag(new byte[rng.nextInt(64)]);
            case 6 -> new IntArrayTag(new int[rng.nextInt(64)]);
            case 7 -> new LongArrayTag(new long[rng.nextInt(64)]);
            case 8 -> new CompoundTag();
            default -> new ListTag();
        };
    }
}
