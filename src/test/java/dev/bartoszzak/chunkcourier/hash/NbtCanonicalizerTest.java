package dev.bartoszzak.chunkcourier.hash;

import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

class NbtCanonicalizerTest {
    @Test
    void insertionOrderDoesNotChangeHash() {
        CompoundTag a = new CompoundTag();
        a.putInt("alpha", 1);
        a.putString("beta", "x");
        a.putLong("gamma", 42);

        CompoundTag b = new CompoundTag();
        b.putLong("gamma", 42);
        b.putInt("alpha", 1);
        b.putString("beta", "x");

        assertArrayEquals(NbtCanonicalizer.hash(a), NbtCanonicalizer.hash(b));
    }

    @Test
    void nestedOrderInvariance() {
        CompoundTag innerA = new CompoundTag();
        innerA.putInt("x", 1);
        innerA.putInt("y", 2);
        CompoundTag a = new CompoundTag();
        a.put("child", innerA);

        CompoundTag innerB = new CompoundTag();
        innerB.putInt("y", 2);
        innerB.putInt("x", 1);
        CompoundTag b = new CompoundTag();
        b.put("child", innerB);

        assertArrayEquals(NbtCanonicalizer.hash(a), NbtCanonicalizer.hash(b));
    }

    @Test
    void valueChangesChangeHash() {
        CompoundTag a = new CompoundTag();
        a.putInt("v", 1);
        CompoundTag b = new CompoundTag();
        b.putInt("v", 2);
        assertFalse(Arrays.equals(NbtCanonicalizer.hash(a), NbtCanonicalizer.hash(b)));
    }

    @Test
    void typeChangesChangeHash() {
        CompoundTag a = new CompoundTag();
        a.putInt("v", 1);
        CompoundTag b = new CompoundTag();
        b.putLong("v", 1);
        assertFalse(Arrays.equals(NbtCanonicalizer.hash(a), NbtCanonicalizer.hash(b)));
    }

    @Test
    void keyRenameChangesHash() {
        CompoundTag a = new CompoundTag();
        a.putInt("v", 1);
        CompoundTag b = new CompoundTag();
        b.putInt("w", 1);
        assertFalse(Arrays.equals(NbtCanonicalizer.hash(a), NbtCanonicalizer.hash(b)));
    }

    @Test
    void allTagTypesEncodable() {
        CompoundTag tag = new CompoundTag();
        tag.putByte("byte", (byte) 3);
        tag.putShort("short", (short) 9);
        tag.putInt("int", 12345);
        tag.putLong("long", 1L << 40);
        tag.putFloat("float", 1.5f);
        tag.putDouble("double", Math.PI);
        tag.put("byteArray", new ByteArrayTag(new byte[]{1, 2, 3}));
        tag.putString("string", "héllo");
        ListTag list = new ListTag();
        list.add(DoubleTag.valueOf(1.0));
        list.add(DoubleTag.valueOf(2.0));
        tag.put("list", list);
        tag.put("intArray", new IntArrayTag(new int[]{7, 8}));
        tag.put("longArray", new LongArrayTag(new long[]{9, 10}));
        CompoundTag nested = new CompoundTag();
        nested.put("empty", new ListTag());
        tag.put("compound", nested);

        byte[] first = NbtCanonicalizer.hash(tag);
        byte[] second = NbtCanonicalizer.hash(tag.copy());
        assertArrayEquals(first, second);
        assertEquals(32, first.length);
    }

    @Test
    void listOrderMatters() {
        ListTag l1 = new ListTag();
        l1.add(IntTag.valueOf(1));
        l1.add(IntTag.valueOf(2));
        ListTag l2 = new ListTag();
        l2.add(IntTag.valueOf(2));
        l2.add(IntTag.valueOf(1));
        CompoundTag a = new CompoundTag();
        a.put("l", l1);
        CompoundTag b = new CompoundTag();
        b.put("l", l2);
        assertFalse(Arrays.equals(NbtCanonicalizer.hash(a), NbtCanonicalizer.hash(b)));
    }

    @Test
    void chunkHashIgnoresVolatileFields() {
        CompoundTag base = minimalChunk();
        CompoundTag noisy = base.copy();
        noisy.putLong("LastUpdate", 999);
        noisy.putLong("InhabitedTime", 123);
        noisy.putBoolean("isLightOn", true);
        noisy.put("UpgradeData", new CompoundTag());
        noisy.put("entities", new ListTag());
        noisy.put("block_ticks", new ListTag());
        noisy.put("fluid_ticks", new ListTag());
        noisy.put("Heightmaps", new CompoundTag());
        noisy.put("carving_mask", new CompoundTag());
        // light data on a section is stripped; the section itself survives
        CompoundTag section = noisy.getListOrEmpty("sections").getCompoundOrEmpty(0);
        section.putByteArray("BlockLight", new byte[2048]);
        section.putByteArray("SkyLight", new byte[2048]);

        assertArrayEquals(NbtCanonicalizer.chunkHash(base), NbtCanonicalizer.chunkHash(noisy));
    }

    @Test
    void chunkHashSeesTerrainChanges() {
        CompoundTag base = minimalChunk();
        CompoundTag changed = base.copy();
        changed.getListOrEmpty("sections").getCompoundOrEmpty(0)
                .getCompoundOrEmpty("block_states").getListOrEmpty("palette")
                .getCompoundOrEmpty(0).putString("Name", "minecraft:diamond_block");
        assertFalse(Arrays.equals(NbtCanonicalizer.chunkHash(base), NbtCanonicalizer.chunkHash(changed)));
    }

    @Test
    void lightOnlySectionsAreDropped() {
        CompoundTag base = minimalChunk();
        CompoundTag withLightSection = base.copy();
        CompoundTag lightOnly = new CompoundTag();
        lightOnly.putByte("Y", (byte) -5);
        lightOnly.putByteArray("SkyLight", new byte[2048]);
        withLightSection.getListOrEmpty("sections").add(lightOnly);

        assertArrayEquals(NbtCanonicalizer.chunkHash(base), NbtCanonicalizer.chunkHash(withLightSection));
    }

    @Test
    void stripDoesNotMutateInputOfChunkHash() {
        CompoundTag chunk = minimalChunk();
        chunk.putBoolean("isLightOn", true);
        NbtCanonicalizer.chunkHash(chunk);
        assertTrue(chunk.getBooleanOr("isLightOn", false));
    }

    static CompoundTag minimalChunk() {
        CompoundTag chunk = new CompoundTag();
        chunk.putInt("DataVersion", 3955);
        chunk.putInt("xPos", 3);
        chunk.putInt("yPos", -4);
        chunk.putInt("zPos", -7);
        chunk.putString("Status", "minecraft:features");

        CompoundTag stone = new CompoundTag();
        stone.putString("Name", "minecraft:stone");
        ListTag statePalette = new ListTag();
        statePalette.add(stone);
        CompoundTag blockStates = new CompoundTag();
        blockStates.put("palette", statePalette);

        ListTag biomePalette = new ListTag();
        biomePalette.add(StringTag.valueOf("minecraft:plains"));
        CompoundTag biomes = new CompoundTag();
        biomes.put("palette", biomePalette);

        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) 0);
        section.put("block_states", blockStates);
        section.put("biomes", biomes);
        ListTag sections = new ListTag();
        sections.add(section);
        chunk.put("sections", sections);
        return chunk;
    }
}
