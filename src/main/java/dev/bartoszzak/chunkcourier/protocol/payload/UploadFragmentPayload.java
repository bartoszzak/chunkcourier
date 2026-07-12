package dev.bartoszzak.chunkcourier.protocol.payload;

import dev.bartoszzak.chunkcourier.ChunkCourier;
import dev.bartoszzak.chunkcourier.protocol.Fragmenter;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * C2S: one fragment of the deflated chunk blob. The byte array is read with a
 * hard cap so a hostile length prefix cannot force a large allocation; the
 * whole packet is additionally bounded by the vanilla 32767-byte serverbound
 * custom-payload limit.
 */
public record UploadFragmentPayload(long assignmentId, int index, byte[] bytes) implements CustomPacketPayload {
    public static final Type<UploadFragmentPayload> TYPE = new Type<>(ChunkCourier.id("upload_fragment"));
    public static final StreamCodec<FriendlyByteBuf, UploadFragmentPayload> CODEC =
            CustomPacketPayload.codec(UploadFragmentPayload::write, UploadFragmentPayload::new);

    public UploadFragmentPayload(FriendlyByteBuf buf) {
        this(buf.readVarLong(), buf.readVarInt(), buf.readByteArray(Fragmenter.FRAGMENT_SIZE));
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeVarLong(assignmentId);
        buf.writeVarInt(index);
        buf.writeByteArray(bytes);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
