package dev.bartoszzak.chunkcourier.protocol.payload;

import dev.bartoszzak.chunkcourier.ChunkCourier;
import dev.bartoszzak.chunkcourier.protocol.ProtocolConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * S2C: verdict for an assignment. Also doubles as a cancellation signal —
 * {@code accepted: false} tells the client to stop working on it.
 */
public record UploadResultPayload(long assignmentId, boolean accepted, String reason) implements CustomPacketPayload {
    public static final Type<UploadResultPayload> TYPE = new Type<>(ChunkCourier.id("upload_result"));
    public static final StreamCodec<FriendlyByteBuf, UploadResultPayload> CODEC =
            CustomPacketPayload.codec(UploadResultPayload::write, UploadResultPayload::new);

    public UploadResultPayload(FriendlyByteBuf buf) {
        this(buf.readVarLong(), buf.readBoolean(), buf.readUtf(ProtocolConstants.MAX_ID_LENGTH));
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeVarLong(assignmentId);
        buf.writeBoolean(accepted);
        buf.writeUtf(reason, ProtocolConstants.MAX_ID_LENGTH);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
