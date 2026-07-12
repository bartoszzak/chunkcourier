package dev.bartoszzak.chunkcourier.client;

import dev.bartoszzak.chunkcourier.ChunkCourier;
import dev.bartoszzak.chunkcourier.config.CourierConfig;
import dev.bartoszzak.chunkcourier.protocol.payload.AssignChunkPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.HandshakeAckPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.HandshakeHelloPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadResultPayload;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents;

/**
 * Client entrypoint. A courier session exists per remote-server connection;
 * singleplayer (where this client *is* the integrated server) never starts
 * one — delegating to yourself would just do the same work twice.
 */
public class ChunkCourierClient implements ClientModInitializer {
    /** Render thread only (all Fabric client play events land there). */
    private static ClientCourierSession session;

    @Override
    public void onInitializeClient() {
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            CourierConfig config = ChunkCourier.config();
            if (!config.enabled || client.hasSingleplayerServer()) {
                return;
            }
            session = new ClientCourierSession(config.debugLogging);
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            if (session != null) {
                session.close();
                session = null;
            }
        });
        // the server's channel announcement can arrive after JOIN; this is the
        // signal that the hello can actually be sent
        ServerboundPlayChannelEvents.REGISTER.register((handler, sender, client, channels) -> {
            if (session != null && channels.contains(HandshakeHelloPayload.TYPE.id())) {
                session.onChannelsRegistered();
            }
        });

        ClientPlayNetworking.registerGlobalReceiver(HandshakeAckPayload.TYPE, (payload, context) -> {
            if (session != null) {
                session.onAck(payload);
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(AssignChunkPayload.TYPE, (payload, context) -> {
            if (session != null) {
                session.onAssign(payload);
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(UploadResultPayload.TYPE, (payload, context) -> {
            if (session != null) {
                session.onResult(payload);
            }
        });

        ChunkCourier.LOGGER.info("[chunkcourier] client initialized");
    }
}
