package dev.bartoszzak.chunkcourier.client;

import dev.bartoszzak.chunkcourier.protocol.ProtocolConstants;
import dev.bartoszzak.chunkcourier.protocol.payload.AssignChunkPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.HandshakeAckPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.HandshakeHelloPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadResultPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.SharedConstants;
import net.minecraft.util.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One server connection's delegation state, driven from the render thread
 * (all Fabric client play handlers land there); the heavy lifting lives in
 * {@link GenWorker}. Created on JOIN, closed on DISCONNECT.
 */
public final class ClientCourierSession {
    private static final Logger LOGGER = LoggerFactory.getLogger("chunkcourier");

    enum State {
        COMPUTING_HASHES, HELLO_READY, HELLO_SENT, ACCEPTED, REJECTED, CLOSED
    }

    private final GenWorker worker;
    private final boolean debugLogging;
    /** Render thread only. */
    private State state = State.COMPUTING_HASHES;
    private Map<String, byte[]> presetHashes;
    private boolean helloChannelOpen;

    /** Written by render thread, read by the worker. */
    volatile boolean closed;
    volatile int uploadTimeoutMs = 3000;
    final Set<Long> canceled = ConcurrentHashMap.newKeySet();
    final AtomicInteger queued = new AtomicInteger();

    private final AtomicLong received = new AtomicLong();
    private final AtomicLong uploaded = new AtomicLong();
    private final AtomicLong accepted = new AtomicLong();

    ClientCourierSession(boolean debugLogging) {
        this.debugLogging = debugLogging;
        this.worker = new GenWorker(this);
        worker.submitHashPass();
    }

    // ------------------------------------------------------------ render-thread events

    /** Worker finished the hash pass (posted to the render thread). */
    void onHashesComputed(Map<String, byte[]> hashes) {
        if (state != State.COMPUTING_HASHES) {
            return;
        }
        presetHashes = hashes;
        state = State.HELLO_READY;
        trySendHello();
    }

    /** The server announced its channels (may happen before or after the hashes finish). */
    void onChannelsRegistered() {
        helloChannelOpen = true;
        trySendHello();
    }

    private void trySendHello() {
        if (state != State.HELLO_READY || presetHashes == null) {
            return;
        }
        if (!helloChannelOpen && !ClientPlayNetworking.canSend(HandshakeHelloPayload.TYPE)) {
            return; // channel not announced yet; onChannelsRegistered will retry
        }
        ClientPlayNetworking.send(new HandshakeHelloPayload(ProtocolConstants.PROTOCOL_VERSION,
                SharedConstants.getCurrentVersion().name(),
                SharedConstants.getCurrentVersion().dataVersion().version(), presetHashes));
        state = State.HELLO_SENT;
        LOGGER.info("[chunkcourier] hello sent with {} preset hashes", presetHashes.size());
    }

    void onAck(HandshakeAckPayload ack) {
        if (state != State.HELLO_SENT) {
            return;
        }
        if (!ack.accepted()) {
            reject("server declined delegation: " + ack.reason());
            return;
        }
        Long seed = ack.dimensionSeeds().get("minecraft:overworld");
        if (seed == null && !ack.dimensionSeeds().isEmpty()) {
            seed = ack.dimensionSeeds().values().iterator().next();
        }
        if (seed == null) {
            reject("ack carried no seeds");
            return;
        }
        if (ack.dimensionSeeds().values().stream().distinct().count() > 1) {
            // vanilla uses one seed everywhere; per-dimension seeds mean a setup
            // we cannot reproduce with a single shadow world
            reject("server has per-dimension seeds");
            return;
        }
        state = State.ACCEPTED;
        uploadTimeoutMs = Math.max(500, ack.uploadTimeoutMs());
        worker.submitBuild(ack.matchedPresetId(), seed, ack.generateStructures());
        LOGGER.info("[chunkcourier] handshake accepted (preset {}, grace {} ms, timeout {} ms, max {} in flight)",
                ack.matchedPresetId(), ack.raceGraceMs(), ack.uploadTimeoutMs(), ack.maxConcurrent());
    }

    void onAssign(AssignChunkPayload assignment) {
        if (state != State.ACCEPTED) {
            worker.declineFromRenderThread(assignment.assignmentId(), "not_ready");
            return;
        }
        if (queued.get() > 64) {
            // runaway server; keep memory bounded and let it fall back
            worker.declineFromRenderThread(assignment.assignmentId(), "overloaded");
            return;
        }
        received.incrementAndGet();
        queued.incrementAndGet();
        worker.submitAssignment(new GenWorker.Assignment(assignment.assignmentId(),
                assignment.dimensionId(), assignment.chunkX(), assignment.chunkZ(), Util.getMillis()));
    }

    void onResult(UploadResultPayload result) {
        if (result.accepted()) {
            accepted.incrementAndGet();
            if (debugLogging) {
                LOGGER.info("[chunkcourier] assignment {} committed by server", result.assignmentId());
            }
        } else {
            canceled.add(result.assignmentId());
            if (debugLogging) {
                LOGGER.info("[chunkcourier] assignment {} released by server: {}",
                        result.assignmentId(), result.reason());
            }
        }
    }

    /** Rejected handshakes free the worker immediately; nothing will ever be assigned. */
    private void reject(String why) {
        state = State.REJECTED;
        worker.shutdownAsync();
        LOGGER.info("[chunkcourier] {} — playing vanilla-style", why);
    }

    void close() {
        state = State.CLOSED;
        closed = true;
        worker.shutdownAsync();
        LOGGER.info("[chunkcourier] session closed ({} assigned, {} uploaded, {} confirmed committed)",
                received.get(), uploaded.get(), accepted.get());
    }

    // ------------------------------------------------------------ worker callbacks

    void countUpload() {
        uploaded.incrementAndGet();
    }

    boolean debug() {
        return debugLogging;
    }
}
