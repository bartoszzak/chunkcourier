package dev.bartoszzak.chunkcourier.protocol.payload;

import dev.bartoszzak.chunkcourier.ChunkCourier;
import dev.bartoszzak.chunkcourier.protocol.ProtocolConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** C2S: client refuses (or abandons) an assignment; server falls back immediately. */
public record AssignmentDeclinePayload(long assignmentId, String reason) implements CustomPacketPayload {
    public static final Type<AssignmentDeclinePayload> TYPE = new Type<>(ChunkCourier.id("assignment_decline"));
    public static final StreamCodec<FriendlyByteBuf, AssignmentDeclinePayload> CODEC =
            CustomPacketPayload.codec(AssignmentDeclinePayload::write, AssignmentDeclinePayload::new);

    public AssignmentDeclinePayload(FriendlyByteBuf buf) {
        this(buf.readVarLong(), buf.readUtf(ProtocolConstants.MAX_ID_LENGTH));
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeVarLong(assignmentId);
        buf.writeUtf(reason, ProtocolConstants.MAX_ID_LENGTH);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
