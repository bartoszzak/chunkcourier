package dev.bartoszzak.chunkcourier.protocol;

/** Protocol-wide constants. Bump {@link #PROTOCOL_VERSION} on any wire or hash format change. */
public final class ProtocolConstants {
    private ProtocolConstants() {
    }

    /**
     * v2: Minecraft 26.2 port. The canonical NBT encoding changed (heterogeneous
     * lists are encoded with a per-element type byte, see NbtCanonicalizer), so
     * hashes are not comparable with v1 peers; the DataVersion gate would refuse
     * them anyway.
     */
    public static final int PROTOCOL_VERSION = 2;

    /** Max entries in the hello's preset-hash map. */
    public static final int MAX_PRESET_HASHES = 8;
    /** Max entries in the ack's per-dimension seed map. */
    public static final int MAX_DIMENSION_SEEDS = 64;
    /** Max string length for ids (dimension/preset ids, reasons). */
    public static final int MAX_ID_LENGTH = 256;
}
