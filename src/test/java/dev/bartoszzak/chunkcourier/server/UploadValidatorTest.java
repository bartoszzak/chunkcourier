package dev.bartoszzak.chunkcourier.server;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the registry-free structural stage with handcrafted hostile tags.
 * Registry checks and the full pipeline run only inside a live server (or the
 * opt-in heavy tests); everything here is pure tag surgery.
 */
class UploadValidatorTest {
    private static final int DATA_VERSION = 3955;
    private static final int MIN_SECTION_Y = -4;   // vanilla overworld: sections -4..19
    private static final int SECTION_COUNT = 24;

    private static String check(CompoundTag tag) {
        return UploadValidator.structuralError(tag, 3, -7, MIN_SECTION_Y, SECTION_COUNT, DATA_VERSION);
    }

    /** A minimal honest FEATURES chunk at (3, -7): one stone section, one-entry palettes. */
    private static CompoundTag validChunk() {
        CompoundTag chunk = new CompoundTag();
        chunk.putInt("DataVersion", DATA_VERSION);
        chunk.putInt("xPos", 3);
        chunk.putInt("yPos", MIN_SECTION_Y);
        chunk.putInt("zPos", -7);
        chunk.putString("Status", "minecraft:features");
        ListTag sections = new ListTag();
        sections.add(section((byte) 0, 1, 1));
        chunk.put("sections", sections);
        return chunk;
    }

    /**
     * Builds a section with the given palette sizes; packed data arrays are
     * sized exactly as vanilla's serializer would (4-bit floor for states,
     * 1-bit floor for biomes).
     */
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
            blockStates.put("data", new LongArrayTag(new long[wordCount(4096, statePaletteSize, 4)]));
        }
        section.put("block_states", blockStates);

        ListTag biomePalette = new ListTag();
        for (int i = 0; i < biomePaletteSize; i++) {
            biomePalette.add(StringTag.valueOf(i == 0 ? "minecraft:plains" : "minecraft:biome_" + i));
        }
        CompoundTag biomes = new CompoundTag();
        biomes.put("palette", biomePalette);
        if (biomePaletteSize > 1) {
            biomes.put("data", new LongArrayTag(new long[wordCount(64, biomePaletteSize, 1)]));
        }
        section.put("biomes", biomes);
        return section;
    }

    private static int wordCount(int entries, int paletteSize, int minBits) {
        int bits = Math.max(minBits, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
        int valuesPerLong = 64 / bits;
        return (entries + valuesPerLong - 1) / valuesPerLong;
    }

    // ------------------------------------------------------------ happy paths

    @Test
    void validMinimalChunkPasses() {
        assertNull(check(validChunk()));
    }

    @Test
    void validMultiPaletteChunkPasses() {
        CompoundTag chunk = validChunk();
        ListTag sections = chunk.getListOrEmpty("sections");
        sections.clear();
        sections.add(section((byte) -4, 5, 3));
        sections.add(section((byte) 19, 2, 2));
        assertNull(check(chunk));
    }

    @Test
    void validChunkWithExtrasPasses() {
        CompoundTag chunk = validChunk();

        ListTag blockEntities = new ListTag();
        CompoundTag chest = new CompoundTag();
        chest.putString("id", "minecraft:chest");
        chest.putInt("x", 3 * 16 + 5);
        chest.putInt("y", 40);
        chest.putInt("z", -7 * 16 + 9);
        blockEntities.add(chest);
        chunk.put("block_entities", blockEntities);

        CompoundTag starts = new CompoundTag();
        starts.put("minecraft:mineshaft", new CompoundTag());
        CompoundTag refs = new CompoundTag();
        refs.put("minecraft:mineshaft", new LongArrayTag(new long[]{123L}));
        CompoundTag structures = new CompoundTag();
        structures.put("starts", starts);
        structures.put("References", refs);
        chunk.put("structures", structures);

        ListTag post = new ListTag();
        for (int i = 0; i < SECTION_COUNT; i++) {
            post.add(new ListTag());
        }
        chunk.put("PostProcessing", post);

        assertNull(check(chunk));
    }

    // ------------------------------------------------------------ header rejections

    @Test
    void missingOrWrongDataVersionRejected() {
        CompoundTag chunk = validChunk();
        chunk.remove("DataVersion");
        assertNotNull(check(chunk));

        chunk = validChunk();
        chunk.putInt("DataVersion", DATA_VERSION + 1);
        assertTrue(check(chunk).contains("DataVersion"));
    }

    @Test
    void positionMismatchesRejected() {
        CompoundTag chunk = validChunk();
        chunk.putInt("xPos", 4);
        assertTrue(check(chunk).contains("xPos"));

        chunk = validChunk();
        chunk.putInt("zPos", 0);
        assertTrue(check(chunk).contains("zPos"));

        chunk = validChunk();
        chunk.putInt("yPos", 0);
        assertTrue(check(chunk).contains("yPos"));

        chunk = validChunk();
        chunk.remove("xPos"); // absent position must not pass as "no mismatch"
        assertNotNull(check(chunk));
    }

    @Test
    void wrongStatusRejected() {
        CompoundTag chunk = validChunk();
        chunk.putString("Status", "minecraft:full");
        assertTrue(check(chunk).contains("status"));

        chunk = validChunk();
        chunk.remove("Status");
        assertNotNull(check(chunk));
    }

    @Test
    void typeConfusionRejected() {
        CompoundTag chunk = validChunk();
        ListTag strings = new ListTag();
        strings.add(StringTag.valueOf("boo"));
        chunk.put("sections", strings);
        assertTrue(check(chunk).contains("sections"));

        chunk = validChunk();
        chunk.putString("sections", "not_a_list");
        assertNotNull(check(chunk));
    }

    // ------------------------------------------------------------ section rejections

    @Test
    void sectionWithoutYRejected() {
        CompoundTag chunk = validChunk();
        chunk.getListOrEmpty("sections").getCompoundOrEmpty(0).remove("Y");
        assertTrue(check(chunk).contains("Y"));
    }

    @Test
    void sectionOutsideWorldRejected() {
        CompoundTag chunk = validChunk();
        chunk.getListOrEmpty("sections").getCompoundOrEmpty(0).putByte("Y", (byte) 20);
        assertTrue(check(chunk).contains("outside world"));

        chunk = validChunk();
        chunk.getListOrEmpty("sections").getCompoundOrEmpty(0).putByte("Y", (byte) -5);
        assertTrue(check(chunk).contains("outside world"));
    }

    @Test
    void duplicateSectionYRejected() {
        CompoundTag chunk = validChunk();
        ListTag sections = chunk.getListOrEmpty("sections");
        sections.add(section((byte) 0, 1, 1));
        assertTrue(check(chunk).contains("duplicate"));
    }

    @Test
    void emptyPaletteRejected() {
        CompoundTag chunk = validChunk();
        chunk.getListOrEmpty("sections").getCompoundOrEmpty(0)
                .getCompoundOrEmpty("block_states").put("palette", new ListTag());
        assertTrue(check(chunk).contains("palette"));
    }

    @Test
    void multiPaletteWithoutDataRejected() {
        CompoundTag chunk = validChunk();
        CompoundTag states = chunk.getListOrEmpty("sections").getCompoundOrEmpty(0)
                .getCompoundOrEmpty("block_states");
        CompoundTag second = new CompoundTag();
        second.putString("Name", "minecraft:dirt");
        states.getListOrEmpty("palette").add(second);
        assertTrue(check(chunk).contains("without data"));
    }

    @Test
    void wrongDataLengthRejected() {
        CompoundTag chunk = validChunk();
        ListTag sections = chunk.getListOrEmpty("sections");
        sections.clear();
        CompoundTag bad = section((byte) 0, 2, 1);
        bad.getCompoundOrEmpty("block_states").put("data", new LongArrayTag(new long[100]));
        sections.add(bad);
        assertTrue(check(chunk).contains("words"));
    }

    @Test
    void malformedPaletteEntryRejected() {
        CompoundTag chunk = validChunk();
        ListTag palette = chunk.getListOrEmpty("sections").getCompoundOrEmpty(0)
                .getCompoundOrEmpty("block_states").getListOrEmpty("palette");
        palette.getCompoundOrEmpty(0).putString("Name", "not a resource location!");
        assertTrue(check(chunk).contains("invalid"));

        chunk = validChunk();
        chunk.getListOrEmpty("sections").getCompoundOrEmpty(0)
                .getCompoundOrEmpty("block_states").getListOrEmpty("palette")
                .getCompoundOrEmpty(0).remove("Name");
        assertTrue(check(chunk).contains("invalid"));
    }

    // ------------------------------------------------------------ block entity rejections

    @Test
    void blockEntityOutsideChunkRejected() {
        CompoundTag chunk = validChunk();
        ListTag blockEntities = new ListTag();
        CompoundTag chest = new CompoundTag();
        chest.putString("id", "minecraft:chest");
        chest.putInt("x", 999);
        chest.putInt("y", 40);
        chest.putInt("z", -7 * 16);
        blockEntities.add(chest);
        chunk.put("block_entities", blockEntities);
        assertTrue(check(chunk).contains("outside chunk"));
    }

    @Test
    void blockEntityAboveWorldRejected() {
        CompoundTag chunk = validChunk();
        ListTag blockEntities = new ListTag();
        CompoundTag chest = new CompoundTag();
        chest.putString("id", "minecraft:chest");
        chest.putInt("x", 3 * 16);
        chest.putInt("y", MIN_SECTION_Y * 16 + SECTION_COUNT * 16); // one block past the top
        chest.putInt("z", -7 * 16);
        blockEntities.add(chest);
        chunk.put("block_entities", blockEntities);
        assertTrue(check(chunk).contains("height"));
    }

    @Test
    void blockEntityWithoutIdRejected() {
        CompoundTag chunk = validChunk();
        ListTag blockEntities = new ListTag();
        CompoundTag nameless = new CompoundTag();
        nameless.putInt("x", 3 * 16);
        nameless.putInt("y", 0);
        nameless.putInt("z", -7 * 16);
        blockEntities.add(nameless);
        chunk.put("block_entities", blockEntities);
        assertTrue(check(chunk).contains("id"));
    }

    // ------------------------------------------------------------ structures / post-processing

    @Test
    void malformedStructuresRejected() {
        CompoundTag chunk = validChunk();
        chunk.putString("structures", "nope");
        assertNotNull(check(chunk));

        chunk = validChunk();
        CompoundTag structures = new CompoundTag();
        CompoundTag starts = new CompoundTag();
        starts.putString("minecraft:mineshaft", "not a compound");
        structures.put("starts", starts);
        chunk.put("structures", structures);
        assertNotNull(check(chunk));

        chunk = validChunk();
        structures = new CompoundTag();
        CompoundTag refs = new CompoundTag();
        refs.put("bad id with spaces", new LongArrayTag(new long[]{1}));
        structures.put("References", refs);
        chunk.put("structures", structures);
        assertNotNull(check(chunk));
    }

    @Test
    void oversizedPostProcessingRejected() {
        CompoundTag chunk = validChunk();
        ListTag post = new ListTag();
        for (int i = 0; i < SECTION_COUNT + 1; i++) {
            post.add(new ListTag());
        }
        chunk.put("PostProcessing", post);
        assertTrue(check(chunk).contains("PostProcessing"));
    }

    // ------------------------------------------------------------ rebuild

    @Test
    void rebuildWhitelistsAndSanitizes() {
        CompoundTag chunk = validChunk();
        // hostile extras that must not survive the rebuild
        chunk.putBoolean("isLightOn", true);
        chunk.put("entities", new ListTag());
        chunk.put("block_ticks", new ListTag());
        chunk.put("Heightmaps", new CompoundTag());
        chunk.put("carving_mask", new CompoundTag());
        chunk.putString("evil_custom_key", "payload");
        CompoundTag section = chunk.getListOrEmpty("sections").getCompoundOrEmpty(0);
        section.putByteArray("BlockLight", new byte[2048]);
        section.putByteArray("SkyLight", new byte[2048]);

        assertNull(check(chunk));
        CompoundTag rebuilt = UploadValidator.rebuild(chunk, MIN_SECTION_Y);

        assertFalse(rebuilt.contains("isLightOn"));
        assertFalse(rebuilt.contains("entities"));
        assertFalse(rebuilt.contains("block_ticks"));
        assertFalse(rebuilt.contains("Heightmaps"));
        assertFalse(rebuilt.contains("carving_mask"));
        assertFalse(rebuilt.contains("evil_custom_key"));
        // no shouldSave marker anymore: SerializableChunkData.read marks loaded
        // proto chunks unsaved by itself in 26.2, so nothing extra is committed
        assertFalse(rebuilt.contains("shouldSave"));
        assertEquals("minecraft:features", rebuilt.getStringOr("Status", ""));
        assertEquals(MIN_SECTION_Y, rebuilt.getIntOr("yPos", 999));

        CompoundTag rebuiltSection = rebuilt.getListOrEmpty("sections").getCompoundOrEmpty(0);
        assertFalse(rebuiltSection.contains("BlockLight"));
        assertFalse(rebuiltSection.contains("SkyLight"));
        assertTrue(rebuiltSection.contains("block_states"));
        assertTrue(rebuiltSection.contains("biomes"));

        // light-only sections do not survive either
        CompoundTag chunkWithLightSection = validChunk();
        ListTag sections = chunkWithLightSection.getListOrEmpty("sections");
        CompoundTag lightOnly = new CompoundTag();
        lightOnly.putByte("Y", (byte) 5);
        lightOnly.putByteArray("SkyLight", new byte[2048]);
        sections.add(lightOnly);
        assertNull(check(chunkWithLightSection));
        assertEquals(1, UploadValidator.rebuild(chunkWithLightSection, MIN_SECTION_Y)
                .getListOrEmpty("sections").size());
    }

    @Test
    void statusMustBeIntTagNotString() {
        CompoundTag chunk = validChunk();
        chunk.putString("DataVersion", String.valueOf(DATA_VERSION)); // right value, wrong tag type
        assertNotNull(check(chunk));
        assertFalse(chunk.get("DataVersion") instanceof IntTag);
    }
}
