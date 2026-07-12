package dev.bartoszzak.chunkcourier.protocol.payload;

import dev.bartoszzak.chunkcourier.ChunkCourier;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * C2S: announces an upload. {@code compressedSize} is the size of the deflated
 * blob the fragments carry (drives reassembly buffer + fragment count),
 * {@code uncompressedSize} bounds the inflater, {@code contentHash} is the
 * SHA-256 of the compressed blob.
 */
public record UploadBeginPayload(long assignmentId, int totalFragments, int compressedSize,
                                 int uncompressedSize, byte[] contentHash) implements CustomPacketPayload {
    public static final Type<UploadBeginPayload> TYPE = new Type<>(ChunkCourier.id("upload_begin"));
    public static final StreamCodec<FriendlyByteBuf, UploadBeginPayload> CODEC =
            CustomPacketPayload.codec(UploadBeginPayload::write, UploadBeginPayload::new);

    public UploadBeginPayload(FriendlyByteBuf buf) {
        this(buf.readVarLong(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), readHash(buf));
    }

    private static byte[] readHash(FriendlyByteBuf buf) {
        byte[] hash = buf.readByteArray(32);
        if (hash.length != 32) {
            throw new DecoderException("content hash length " + hash.length);
        }
        return hash;
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeVarLong(assignmentId);
        buf.writeVarInt(totalFragments);
        buf.writeVarInt(compressedSize);
        buf.writeVarInt(uncompressedSize);
        buf.writeByteArray(contentHash);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
