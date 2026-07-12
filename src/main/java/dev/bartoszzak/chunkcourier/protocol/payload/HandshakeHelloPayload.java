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
 * C2S: client offers its generation-stack hashes, one per world preset it can
 * reconstruct. Decoded on the server from untrusted input: every count and
 * length is capped before allocation.
 */
public record HandshakeHelloPayload(int protocolVersion, String mcVersion, int dataVersion,
                                    Map<String, byte[]> presetHashes) implements CustomPacketPayload {
    public static final Type<HandshakeHelloPayload> TYPE = new Type<>(ChunkCourier.id("handshake_hello"));
    public static final StreamCodec<FriendlyByteBuf, HandshakeHelloPayload> CODEC =
            CustomPacketPayload.codec(HandshakeHelloPayload::write, HandshakeHelloPayload::new);

    public HandshakeHelloPayload(FriendlyByteBuf buf) {
        this(buf.readVarInt(), buf.readUtf(64), buf.readVarInt(), readHashes(buf));
    }

    private static Map<String, byte[]> readHashes(FriendlyByteBuf buf) {
        int count = buf.readVarInt();
        if (count < 0 || count > ProtocolConstants.MAX_PRESET_HASHES) {
            throw new DecoderException("preset hash count " + count);
        }
        Map<String, byte[]> map = new LinkedHashMap<>(count * 2);
        for (int i = 0; i < count; i++) {
            String key = buf.readUtf(ProtocolConstants.MAX_ID_LENGTH);
            byte[] hash = buf.readByteArray(32);
            if (hash.length != 32) {
                throw new DecoderException("preset hash length " + hash.length);
            }
            map.put(key, hash);
        }
        return map;
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeVarInt(protocolVersion);
        buf.writeUtf(mcVersion, 64);
        buf.writeVarInt(dataVersion);
        buf.writeVarInt(presetHashes.size());
        presetHashes.forEach((key, hash) -> {
            buf.writeUtf(key, ProtocolConstants.MAX_ID_LENGTH);
            buf.writeByteArray(hash);
        });
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
