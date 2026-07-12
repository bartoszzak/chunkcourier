package dev.bartoszzak.chunkcourier.hash;

import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.EndTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Deterministic NBT encoding + hashing. Vanilla NBT serialization does not
 * define compound key order (it iterates a hash map), so two identical tags
 * can serialize differently; this encoder sorts compound keys by their UTF-8
 * bytes and writes fixed big-endian scalars, giving a stable byte stream for
 * hashing. Since 1.21.5 in-memory lists may be heterogeneous, so lists are
 * encoded with a per-element type byte instead of a single element-type header
 * (hash format v2, see ProtocolConstants). Used by the generation-stack hash,
 * the parity test, and the verification sampler.
 */
public final class NbtCanonicalizer {
    private NbtCanonicalizer() {
    }

    /** Chunk fields that legitimately differ between two honest generations (see DESIGN.md §8). */
    private static final String[] NON_CANONICAL_CHUNK_FIELDS = {
            "LastUpdate", "InhabitedTime", "entities", "block_ticks", "fluid_ticks",
            "isLightOn", "Heightmaps", "carving_mask", "blending_data",
            "below_zero_retrogen", "UpgradeData"
    };
    private static final String[] NON_CANONICAL_SECTION_FIELDS = {"BlockLight", "SkyLight"};

    public static byte[] hash(Tag tag) {
        MessageDigest digest = newSha256();
        try (DataOutputStream out = new DataOutputStream(
                new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
            writeCanonical(tag, out);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // null sink cannot actually throw
        }
        return digest.digest();
    }

    /**
     * Hash of a serialized chunk with all non-deterministic fields removed.
     * The input is not modified.
     */
    public static byte[] chunkHash(CompoundTag chunkTag) {
        CompoundTag copy = chunkTag.copy();
        stripNonCanonical(copy);
        return hash(copy);
    }

    /**
     * Removes fields that differ between honest generations of the same chunk
     * (timestamps, lighting, entities, game-time-relative tick queues).
     * Sections that carry nothing but light data are dropped entirely.
     * Mutates the given tag. Also used to trim uploads client-side: everything
     * stripped here is data the server would discard or recompute anyway.
     */
    public static void stripNonCanonical(CompoundTag chunkTag) {
        for (String key : NON_CANONICAL_CHUNK_FIELDS) {
            chunkTag.remove(key);
        }
        if (chunkTag.get("sections") instanceof ListTag sections) {
            List<Tag> kept = new ArrayList<>(sections.size());
            for (Tag element : sections) {
                if (!(element instanceof CompoundTag section)) {
                    continue;
                }
                for (String key : NON_CANONICAL_SECTION_FIELDS) {
                    section.remove(key);
                }
                if (section.get("block_states") instanceof CompoundTag || section.get("biomes") instanceof CompoundTag) {
                    kept.add(section);
                }
            }
            sections.clear();
            sections.addAll(kept);
        }
    }

    public static void writeCanonical(Tag tag, DataOutput out) throws IOException {
        out.writeByte(tag.getId());
        writeBody(tag, out);
    }

    private static void writeBody(Tag tag, DataOutput out) throws IOException {
        switch (tag) {
            case EndTag ignored -> {
            }
            case ByteTag t -> out.writeByte(t.byteValue());
            case ShortTag t -> out.writeShort(t.shortValue());
            case IntTag t -> out.writeInt(t.intValue());
            case LongTag t -> out.writeLong(t.longValue());
            case FloatTag t -> out.writeFloat(t.floatValue());
            case DoubleTag t -> out.writeDouble(t.doubleValue());
            case ByteArrayTag t -> {
                byte[] data = t.getAsByteArray();
                out.writeInt(data.length);
                out.write(data);
            }
            case StringTag t -> writeString(t.value(), out);
            case ListTag t -> {
                // lists may be heterogeneous in memory since 1.21.5, so each
                // element carries its own type byte (hash format v2)
                out.writeInt(t.size());
                for (Tag element : t) {
                    out.writeByte(element.getId());
                    writeBody(element, out);
                }
            }
            case CompoundTag t -> {
                List<String> keys = new ArrayList<>(t.keySet());
                keys.sort(NbtCanonicalizer::compareUtf8);
                out.writeInt(keys.size());
                for (String key : keys) {
                    writeString(key, out);
                    Tag value = t.get(key);
                    out.writeByte(value.getId());
                    writeBody(value, out);
                }
            }
            case IntArrayTag t -> {
                int[] data = t.getAsIntArray();
                out.writeInt(data.length);
                for (int v : data) {
                    out.writeInt(v);
                }
            }
            case LongArrayTag t -> {
                long[] data = t.getAsLongArray();
                out.writeInt(data.length);
                for (long v : data) {
                    out.writeLong(v);
                }
            }
            default -> throw new IllegalArgumentException("unknown tag type " + tag.getId());
        }
    }

    private static void writeString(String value, DataOutput out) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static int compareUtf8(String a, String b) {
        return Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 unavailable", e);
        }
    }
}
