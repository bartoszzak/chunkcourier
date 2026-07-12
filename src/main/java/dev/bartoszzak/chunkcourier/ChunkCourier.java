package dev.bartoszzak.chunkcourier;

import dev.bartoszzak.chunkcourier.config.CourierConfig;
import dev.bartoszzak.chunkcourier.protocol.payload.AssignChunkPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.AssignmentDeclinePayload;
import dev.bartoszzak.chunkcourier.protocol.payload.HandshakeAckPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.HandshakeHelloPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadBeginPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadFragmentPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadResultPayload;
import dev.bartoszzak.chunkcourier.server.DelegationManager;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Common entrypoint: payload types (both sides need them registered), the
 * server-side receive handlers, and the delegation manager's lifecycle hooks.
 * Everything here also runs on physical clients so an integrated server with
 * LAN guests behaves like a dedicated one; the guests' shadow worlds are never
 * delegated because only levels announced via {@code ServerLevelEvents.LOAD}
 * are eligible (DESIGN.md §6).
 */
public class ChunkCourier implements ModInitializer {
    public static final String MOD_ID = "chunkcourier";
    public static final Logger LOGGER = LoggerFactory.getLogger("chunkcourier");

    private static CourierConfig config;

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    public static synchronized CourierConfig config() {
        if (config == null) {
            config = CourierConfig.load(FabricLoader.getInstance().getConfigDir().resolve("chunkcourier.json"));
        }
        return config;
    }

    @Override
    public void onInitialize() {
        PayloadTypeRegistry.serverboundPlay().register(HandshakeHelloPayload.TYPE, HandshakeHelloPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(AssignmentDeclinePayload.TYPE, AssignmentDeclinePayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(UploadBeginPayload.TYPE, UploadBeginPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(UploadFragmentPayload.TYPE, UploadFragmentPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(HandshakeAckPayload.TYPE, HandshakeAckPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(AssignChunkPayload.TYPE, AssignChunkPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(UploadResultPayload.TYPE, UploadResultPayload.CODEC);

        // All handlers run on the server thread (fabric-networking-api-v1 contract).
        ServerPlayNetworking.registerGlobalReceiver(HandshakeHelloPayload.TYPE, (payload, context) -> {
            DelegationManager manager = DelegationManager.get(context.server());
            if (manager != null) {
                manager.handleHello(context.player(), payload);
            } else if (ServerPlayNetworking.canSend(context.player(), HandshakeAckPayload.TYPE)) {
                ServerPlayNetworking.send(context.player(), HandshakeAckPayload.rejected("disabled"));
            }
        });
        ServerPlayNetworking.registerGlobalReceiver(AssignmentDeclinePayload.TYPE, (payload, context) -> {
            DelegationManager manager = DelegationManager.get(context.server());
            if (manager != null) {
                manager.handleDecline(context.player(), payload);
            }
        });
        ServerPlayNetworking.registerGlobalReceiver(UploadBeginPayload.TYPE, (payload, context) -> {
            DelegationManager manager = DelegationManager.get(context.server());
            if (manager != null) {
                manager.handleUploadBegin(context.player(), payload);
            }
        });
        ServerPlayNetworking.registerGlobalReceiver(UploadFragmentPayload.TYPE, (payload, context) -> {
            DelegationManager manager = DelegationManager.get(context.server());
            if (manager != null) {
                manager.handleFragment(context.player(), payload);
            }
        });

        // STARTING (not STARTED): the manager must exist before ServerLevelEvents.LOAD
        // fires for the initial levels during createLevels.
        ServerLifecycleEvents.SERVER_STARTING.register(server ->
                DelegationManager.onServerStarting(server, config()));
        ServerLifecycleEvents.SERVER_STOPPING.register(DelegationManager::onServerStopping);
        ServerLevelEvents.LOAD.register((server, level) -> {
            DelegationManager manager = DelegationManager.get(server);
            if (manager != null) {
                manager.onLevelLoad(level);
            }
        });
        ServerLevelEvents.UNLOAD.register((server, level) -> {
            DelegationManager manager = DelegationManager.get(server);
            if (manager != null) {
                manager.onLevelUnload(level);
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            DelegationManager manager = DelegationManager.get(server);
            if (manager != null) {
                manager.onDisconnect(handler.getPlayer().getUUID());
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            DelegationManager manager = DelegationManager.get(server);
            if (manager != null) {
                manager.tick();
            }
        });

        LOGGER.info("[chunkcourier] initialized (enabled={}, mode={})", config().enabled, config().mode);
    }
}
