package dev.bartoszzak.chunkcourier.protocol.payload;

import dev.bartoszzak.chunkcourier.ChunkCourier;
import dev.bartoszzak.chunkcourier.protocol.ProtocolConstants;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * S2C: handshake verdict. On acceptance carries everything the client needs to
 * reconstruct the server's generator: per-dimension seeds (identical in
 * vanilla), the matched preset id, the generate-structures flag, and the
 * delegation timing parameters.
 */
public record HandshakeAckPayload(boolean accepted, String reason, String matchedPresetId,
                                  Map<String, Long> dimensionSeeds, boolean generateStructures,
                                  int raceGraceMs, int uploadTimeoutMs, int maxConcurrent)
        implements CustomPacketPayload {
    public static final Type<HandshakeAckPayload> TYPE = new Type<>(ChunkCourier.id("handshake_ack"));
    public static final StreamCodec<FriendlyByteBuf, HandshakeAckPayload> CODEC =
            CustomPacketPayload.codec(HandshakeAckPayload::write, HandshakeAckPayload::new);

    public HandshakeAckPayload(FriendlyByteBuf buf) {
        this(buf.readBoolean(), buf.readUtf(ProtocolConstants.MAX_ID_LENGTH),
                buf.readUtf(ProtocolConstants.MAX_ID_LENGTH), readSeeds(buf), buf.readBoolean(),
                buf.readVarInt(), buf.readVarInt(), buf.readVarInt());
    }

    private static Map<String, Long> readSeeds(FriendlyByteBuf buf) {
        int count = buf.readVarInt();
        if (count < 0 || count > ProtocolConstants.MAX_DIMENSION_SEEDS) {
            throw new DecoderException("dimension seed count " + count);
        }
        Map<String, Long> map = new LinkedHashMap<>(count * 2);
        for (int i = 0; i < count; i++) {
            map.put(buf.readUtf(ProtocolConstants.MAX_ID_LENGTH), buf.readLong());
        }
        return map;
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeBoolean(accepted);
        buf.writeUtf(reason, ProtocolConstants.MAX_ID_LENGTH);
        buf.writeUtf(matchedPresetId, ProtocolConstants.MAX_ID_LENGTH);
        buf.writeVarInt(dimensionSeeds.size());
        dimensionSeeds.forEach((id, seed) -> {
            buf.writeUtf(id, ProtocolConstants.MAX_ID_LENGTH);
            buf.writeLong(seed);
        });
        buf.writeBoolean(generateStructures);
        buf.writeVarInt(raceGraceMs);
        buf.writeVarInt(uploadTimeoutMs);
        buf.writeVarInt(maxConcurrent);
    }

    public static HandshakeAckPayload rejected(String reason) {
        return new HandshakeAckPayload(false, reason, "", Map.of(), false, 0, 0, 0);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
