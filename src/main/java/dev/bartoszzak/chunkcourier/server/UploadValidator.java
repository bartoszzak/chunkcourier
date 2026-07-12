package dev.bartoszzak.chunkcourier.server;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.HashSet;
import java.util.Set;

/**
 * Validates an uploaded chunk tag and rebuilds it from a whitelist. The input
 * is hostile-quality: every check here runs before the tag is handed to
 * {@code SerializableChunkData.parse}. The rebuild (rather than a strip)
 * guarantees nothing survives that was not explicitly validated — unknown
 * top-level keys, client lighting, entities, tick queues and carving masks are
 * all absent from the committed tag by construction.
 *
 * <p>Structure *piece* NBT is deep and vanilla already loads it tolerantly
 * (unknown ids are skipped, references further than 8 chunks are discarded,
 * piece deserialization failures null out the start), so this validator checks
 * `structures` shallowly (shape, counts, registry membership) and leaves deep
 * parsing to vanilla's guarded loader.
 *
 * <p>In-memory NBT lists may be heterogeneous since 1.21.5, so list checks
 * verify every element's type, not a per-list element type.
 *
 * <p>The purely structural stage ({@link #structuralError}) needs no
 * registries and is unit-tested without booting Minecraft.
 */
public final class UploadValidator {
    /** Serialized name of the status delegated chunks must arrive at. */
    public static final String EXPECTED_STATUS = "minecraft:features";

    private static final int MAX_SECTIONS = 64;             // tallest datapack world is 4064 blocks = 254 sections; vanilla is 24
    private static final int MAX_BLOCK_ENTITIES = 8192;
    private static final int MAX_STRUCTURE_ENTRIES = 128;
    private static final int MAX_REFERENCE_POSITIONS = 4096;
    private static final int MAX_POST_PROCESS_PER_SECTION = 4096;

    private UploadValidator() {
    }

    public record Result(CompoundTag tag, String error) {
        public boolean isOk() {
            return tag != null;
        }

        static Result ok(CompoundTag tag) {
            return new Result(tag, null);
        }

        static Result error(String reason) {
            return new Result(null, reason);
        }
    }

    /**
     * Full validation against a live level (structural + registry checks),
     * returning the rebuilt, commit-ready tag.
     */
    public static Result validateAndRebuild(ServerLevel level, ChunkPos pos, CompoundTag tag, int expectedDataVersion) {
        String structural = structuralError(tag, pos.x(), pos.z(), level.getMinSectionY(),
                level.getSectionsCount(), expectedDataVersion);
        if (structural != null) {
            return Result.error(structural);
        }
        String registries = registryError(level, tag);
        if (registries != null) {
            return Result.error(registries);
        }
        return Result.ok(rebuild(tag, level.getMinSectionY()));
    }

    /**
     * Registry-free structural validation. Returns {@code null} when the tag
     * is acceptable, otherwise a short reason.
     */
    public static String structuralError(CompoundTag tag, int chunkX, int chunkZ,
                                         int minSectionY, int sectionCount, int expectedDataVersion) {
        if (!(tag.get("DataVersion") instanceof IntTag dv)) {
            return "missing DataVersion";
        }
        if (dv.intValue() != expectedDataVersion) {
            return "DataVersion " + dv.intValue() + " != server " + expectedDataVersion;
        }
        if (!(tag.get("xPos") instanceof IntTag x) || x.intValue() != chunkX) {
            return "xPos mismatch";
        }
        if (!(tag.get("zPos") instanceof IntTag z) || z.intValue() != chunkZ) {
            return "zPos mismatch";
        }
        if (tag.get("yPos") instanceof IntTag y && y.intValue() != minSectionY) {
            return "yPos " + y.intValue() + " != level min section " + minSectionY;
        }
        if (!(tag.get("Status") instanceof StringTag status) || !EXPECTED_STATUS.equals(status.value())) {
            return "status is not " + EXPECTED_STATUS;
        }

        ListTag sections = typedList(tag, "sections", Tag.TAG_COMPOUND);
        if (sections == null) {
            return "sections is not a compound list";
        }
        if (sections.size() > Math.min(sectionCount + 2, MAX_SECTIONS)) {
            return "too many sections: " + sections.size();
        }
        Set<Integer> seenY = new HashSet<>();
        for (Tag element : sections) {
            CompoundTag section = (CompoundTag) element;
            if (!(section.get("Y") instanceof ByteTag yTag)) {
                return "section without Y";
            }
            int sectionY = yTag.byteValue();
            int index = sectionY - minSectionY;
            if (index < 0 || index >= sectionCount) {
                return "section Y " + sectionY + " outside world";
            }
            if (!seenY.add(sectionY)) {
                return "duplicate section Y " + sectionY;
            }
            String error = paletteError(section, "block_states", 4096, 4, "Name");
            if (error == null) {
                error = paletteError(section, "biomes", 64, 1, null);
            }
            if (error != null) {
                return "section Y " + sectionY + ": " + error;
            }
        }

        ListTag blockEntities = typedList(tag, "block_entities", Tag.TAG_COMPOUND);
        if (blockEntities == null) {
            return "block_entities is not a compound list";
        }
        if (blockEntities.size() > MAX_BLOCK_ENTITIES) {
            return "too many block entities: " + blockEntities.size();
        }
        for (Tag element : blockEntities) {
            CompoundTag be = (CompoundTag) element;
            if (!(be.get("id") instanceof StringTag id) || Identifier.tryParse(id.value()) == null) {
                return "block entity without valid id";
            }
            if (!(be.get("x") instanceof IntTag bx) || !(be.get("y") instanceof IntTag by)
                    || !(be.get("z") instanceof IntTag bz)) {
                return "block entity without position";
            }
            if ((bx.intValue() >> 4) != chunkX || (bz.intValue() >> 4) != chunkZ) {
                return "block entity outside chunk";
            }
            int minY = minSectionY * 16;
            if (by.intValue() < minY || by.intValue() >= minY + sectionCount * 16) {
                return "block entity outside world height";
            }
        }

        String structures = structuresShapeError(tag);
        if (structures != null) {
            return structures;
        }

        if (tag.contains("PostProcessing")) {
            ListTag post = typedList(tag, "PostProcessing", Tag.TAG_LIST);
            if (post == null) {
                return "PostProcessing is not a list of lists";
            }
            if (post.size() > sectionCount) {
                return "PostProcessing has " + post.size() + " section lists, level has " + sectionCount;
            }
            for (Tag element : post) {
                if (!(element instanceof ListTag inner)) {
                    return "PostProcessing entry is not a list";
                }
                if (inner.size() > MAX_POST_PROCESS_PER_SECTION) {
                    return "PostProcessing section list too long: " + inner.size();
                }
            }
        }
        return null;
    }

    /**
     * Palette shape + packed-data length math, mirroring what
     * {@code PalettedContainer}'s codec would enforce by throwing during
     * {@code SerializableChunkData.parse}. {@code entries} is 4096 for block
     * states (16^3) or 64 for biomes (4^3); {@code minBits} is the
     * serialization floor (4 for states, 1 for biomes when more than one entry).
     */
    private static String paletteError(CompoundTag section, String key, int entries, int minBits, String requiredField) {
        if (!section.contains(key)) {
            return null; // absent container is legal; vanilla substitutes an empty one
        }
        if (!(section.get(key) instanceof CompoundTag container)) {
            return key + " is not a compound";
        }
        if (!(container.get("palette") instanceof ListTag palette) || palette.isEmpty()) {
            return key + " palette missing or empty";
        }
        if (palette.size() > entries) {
            return key + " palette larger than container: " + palette.size();
        }
        for (Tag entry : palette) {
            if (requiredField != null) {
                if (!(entry instanceof CompoundTag c) || !(c.get(requiredField) instanceof StringTag name)
                        || Identifier.tryParse(name.value()) == null) {
                    return key + " palette entry invalid";
                }
            } else if (!(entry instanceof StringTag name) || Identifier.tryParse(name.value()) == null) {
                return key + " palette entry invalid";
            }
        }
        boolean hasData = container.contains("data");
        if (palette.size() == 1) {
            return null; // single-entry palette carries no data (vanilla omits it; extra data is ignored on read)
        }
        if (!hasData) {
            return key + " multi-entry palette without data";
        }
        if (!(container.get("data") instanceof LongArrayTag data)) {
            return key + " data is not a long array";
        }
        int bits = Math.max(minBits, ceilLog2(palette.size()));
        int valuesPerLong = 64 / bits;
        int expectedWords = (entries + valuesPerLong - 1) / valuesPerLong;
        if (data.getAsLongArray().length != expectedWords) {
            return key + " data has " + data.getAsLongArray().length + " words, expected " + expectedWords;
        }
        return null;
    }

    private static String structuresShapeError(CompoundTag tag) {
        if (!tag.contains("structures")) {
            return null;
        }
        if (!(tag.get("structures") instanceof CompoundTag structures)) {
            return "structures is not a compound";
        }
        if (structures.contains("starts")) {
            if (!(structures.get("starts") instanceof CompoundTag starts)) {
                return "structure starts is not a compound";
            }
            if (starts.keySet().size() > MAX_STRUCTURE_ENTRIES) {
                return "too many structure starts";
            }
            for (String key : starts.keySet()) {
                if (Identifier.tryParse(key) == null) {
                    return "structure start key is not an id: " + key;
                }
                if (!(starts.get(key) instanceof CompoundTag)) {
                    return "structure start is not a compound: " + key;
                }
            }
        }
        if (structures.contains("References")) {
            if (!(structures.get("References") instanceof CompoundTag refs)) {
                return "structure References is not a compound";
            }
            if (refs.keySet().size() > MAX_STRUCTURE_ENTRIES) {
                return "too many structure references";
            }
            for (String key : refs.keySet()) {
                if (Identifier.tryParse(key) == null) {
                    return "structure reference key is not an id: " + key;
                }
                if (!(refs.get(key) instanceof LongArrayTag positions)) {
                    return "structure reference is not a long array: " + key;
                }
                if (positions.getAsLongArray().length > MAX_REFERENCE_POSITIONS) {
                    return "structure reference list too long: " + key;
                }
            }
        }
        return null;
    }

    /** Registry-membership checks that need a live level. */
    private static String registryError(ServerLevel level, CompoundTag tag) {
        var biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        var structureRegistry = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);

        for (Tag element : tag.getListOrEmpty("sections")) {
            if (!(element instanceof CompoundTag section)) {
                continue; // structural stage already rejected non-compound elements
            }
            if (section.get("block_states") instanceof CompoundTag states) {
                for (Tag entry : states.getListOrEmpty("palette")) {
                    String name = entry instanceof CompoundTag c ? c.getStringOr("Name", "") : "";
                    Identifier id = Identifier.tryParse(name);
                    if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) {
                        return "unknown block " + name;
                    }
                }
            }
            if (section.get("biomes") instanceof CompoundTag biomes) {
                for (Tag entry : biomes.getListOrEmpty("palette")) {
                    String name = entry instanceof StringTag s ? s.value() : "";
                    Identifier id = Identifier.tryParse(name);
                    if (id == null || !biomeRegistry.containsKey(id)) {
                        return "unknown biome " + name;
                    }
                }
            }
        }
        for (Tag element : tag.getListOrEmpty("block_entities")) {
            String id = element instanceof CompoundTag be ? be.getStringOr("id", "") : "";
            Identifier parsed = Identifier.tryParse(id);
            if (parsed == null || !BuiltInRegistries.BLOCK_ENTITY_TYPE.containsKey(parsed)) {
                return "unknown block entity type " + id;
            }
        }
        if (tag.get("structures") instanceof CompoundTag structures) {
            if (structures.get("starts") instanceof CompoundTag starts) {
                for (String key : starts.keySet()) {
                    Identifier id = Identifier.tryParse(key);
                    if (id == null || !structureRegistry.containsKey(id)) {
                        return "unknown structure " + key;
                    }
                }
            }
            if (structures.get("References") instanceof CompoundTag refs) {
                for (String key : refs.keySet()) {
                    Identifier id = Identifier.tryParse(key);
                    if (id == null || !structureRegistry.containsKey(id)) {
                        return "unknown referenced structure " + key;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Builds the commit tag from scratch: only whitelisted, already-validated
     * fields are copied; sections keep only Y/block_states/biomes. Persistence
     * needs no marker field on this line: {@code SerializableChunkData.read}
     * sets the persisted status on the loaded ProtoChunk, which marks it
     * unsaved, so a committed chunk is written to disk on unload.
     */
    static CompoundTag rebuild(CompoundTag tag, int minSectionY) {
        CompoundTag out = new CompoundTag();
        out.putInt("DataVersion", tag.getIntOr("DataVersion", 0));
        out.putInt("xPos", tag.getIntOr("xPos", 0));
        out.putInt("yPos", minSectionY);
        out.putInt("zPos", tag.getIntOr("zPos", 0));
        out.putString("Status", EXPECTED_STATUS);

        ListTag sections = new ListTag();
        for (Tag element : tag.getListOrEmpty("sections")) {
            if (!(element instanceof CompoundTag section)) {
                continue;
            }
            CompoundTag copy = new CompoundTag();
            copy.putByte("Y", section.getByteOr("Y", (byte) 0));
            if (section.get("block_states") instanceof CompoundTag states) {
                copy.put("block_states", states.copy());
            }
            if (section.get("biomes") instanceof CompoundTag biomes) {
                copy.put("biomes", biomes.copy());
            }
            if (copy.contains("block_states") || copy.contains("biomes")) {
                sections.add(copy);
            }
        }
        out.put("sections", sections);

        if (tag.get("block_entities") instanceof ListTag blockEntities) {
            out.put("block_entities", blockEntities.copy());
        }
        if (tag.get("structures") instanceof CompoundTag structures) {
            out.put("structures", structures.copy());
        }
        if (tag.get("PostProcessing") instanceof ListTag postProcessing) {
            out.put("PostProcessing", postProcessing.copy());
        }
        return out;
    }

    private static int ceilLog2(int value) {
        return 32 - Integer.numberOfLeadingZeros(value - 1);
    }

    /**
     * Fetches a list, rejecting element-type confusion: an absent key yields
     * an empty list, but a present non-list value or a list containing any
     * element of the wrong type yields {@code null}. Lists are heterogeneous
     * in memory since 1.21.5, so every element is checked. Without this, a
     * hostile list of the wrong type would silently read back as empty (or
     * worse, mixed) downstream.
     */
    private static ListTag typedList(CompoundTag tag, String key, int elementType) {
        if (!tag.contains(key)) {
            return new ListTag();
        }
        if (!(tag.get(key) instanceof ListTag list)) {
            return null;
        }
        for (Tag element : list) {
            if (element.getId() != elementType) {
                return null;
            }
        }
        return list;
    }
}
