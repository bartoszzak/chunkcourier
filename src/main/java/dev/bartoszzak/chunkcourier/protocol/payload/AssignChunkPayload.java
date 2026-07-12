package dev.bartoszzak.chunkcourier.protocol.payload;

import dev.bartoszzak.chunkcourier.ChunkCourier;
import dev.bartoszzak.chunkcourier.protocol.ProtocolConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** S2C: generate this chunk and upload it. */
public record AssignChunkPayload(long assignmentId, String dimensionId, int chunkX, int chunkZ)
        implements CustomPacketPayload {
    public static final Type<AssignChunkPayload> TYPE = new Type<>(ChunkCourier.id("assign_chunk"));
    public static final StreamCodec<FriendlyByteBuf, AssignChunkPayload> CODEC =
            CustomPacketPayload.codec(AssignChunkPayload::write, AssignChunkPayload::new);

    public AssignChunkPayload(FriendlyByteBuf buf) {
        this(buf.readVarLong(), buf.readUtf(ProtocolConstants.MAX_ID_LENGTH), buf.readInt(), buf.readInt());
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeVarLong(assignmentId);
        buf.writeUtf(dimensionId, ProtocolConstants.MAX_ID_LENGTH);
        buf.writeInt(chunkX);
        buf.writeInt(chunkZ);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
