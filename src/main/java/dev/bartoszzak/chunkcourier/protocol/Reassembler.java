package dev.bartoszzak.chunkcourier.protocol;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Reassembles one upload from its fragments. Every input is treated as
 * hostile-quality: sizes, counts and indices are validated against the caps
 * declared in {@code UploadBegin}, and the final blob is checked against the
 * announced SHA-256 before it is handed to the validator.
 *
 * <p>Not thread-safe; the owner confines each instance to one thread (the
 * server thread for packet handling).
 */
public final class Reassembler {
    public enum State {
        RECEIVING,
        COMPLETE,
        FAILED
    }

    private final long assignmentId;
    private final int totalFragments;
    private final int declaredSize;
    private final byte[] expectedSha256;
    private final byte[] data;
    private final boolean[] seen;
    private int receivedCount;
    private int receivedBytes;
    private State state = State.RECEIVING;
    private String failure = "";

    private Reassembler(long assignmentId, int totalFragments, int declaredSize, byte[] expectedSha256) {
        this.assignmentId = assignmentId;
        this.totalFragments = totalFragments;
        this.declaredSize = declaredSize;
        this.expectedSha256 = expectedSha256;
        this.data = new byte[declaredSize];
        this.seen = new boolean[totalFragments];
    }

    /**
     * Validates the UploadBegin fields and creates a reassembler, or returns
     * null with a reason via {@code error} if the declaration is unacceptable.
     *
     * @param declaredSize size in bytes of the (compressed) blob being uploaded
     * @param maxBytes     server cap on the reassembled blob (config maxUploadBytes)
     */
    public static Result begin(long assignmentId, int totalFragments, int declaredSize, byte[] sha256, int maxBytes) {
        if (declaredSize < 0 || declaredSize > maxBytes) {
            return Result.error("declared size " + declaredSize + " outside [0, " + maxBytes + "]");
        }
        if (sha256 == null || sha256.length != 32) {
            return Result.error("content hash must be 32 bytes");
        }
        int expectedFragments = Fragmenter.fragmentCount(declaredSize, Fragmenter.FRAGMENT_SIZE);
        if (totalFragments != expectedFragments) {
            return Result.error("totalFragments " + totalFragments + " does not match declared size (expected " + expectedFragments + ")");
        }
        return Result.ok(new Reassembler(assignmentId, totalFragments, declaredSize, sha256.clone()));
    }

    /**
     * Accepts one fragment. Returns the new state; on {@link State#FAILED} the
     * reason is available via {@link #failureReason()}. Duplicate or
     * out-of-range fragments fail the whole upload (a well-behaved client
     * never produces them, so they signal a bug or corruption).
     */
    public State accept(int index, byte[] bytes) {
        if (state != State.RECEIVING) {
            return state;
        }
        if (index < 0 || index >= totalFragments) {
            return fail("fragment index " + index + " outside [0, " + totalFragments + ")");
        }
        if (seen[index]) {
            return fail("duplicate fragment " + index);
        }
        if (bytes == null) {
            return fail("null fragment payload");
        }
        int offset = index * Fragmenter.FRAGMENT_SIZE;
        int expectedLen = Math.min(declaredSize - offset, Fragmenter.FRAGMENT_SIZE);
        if (declaredSize == 0) {
            expectedLen = 0; // single empty fragment convention
        }
        if (bytes.length != expectedLen) {
            return fail("fragment " + index + " has " + bytes.length + " bytes, expected " + expectedLen);
        }
        System.arraycopy(bytes, 0, data, offset, bytes.length);
        seen[index] = true;
        receivedCount++;
        receivedBytes += bytes.length;
        if (receivedCount == totalFragments) {
            if (receivedBytes != declaredSize) {
                return fail("reassembled " + receivedBytes + " bytes, declared " + declaredSize);
            }
            byte[] digest = sha256(data);
            if (!MessageDigest.isEqual(digest, expectedSha256)) {
                return fail("content hash mismatch");
            }
            state = State.COMPLETE;
        }
        return state;
    }

    private State fail(String reason) {
        state = State.FAILED;
        failure = reason;
        return state;
    }

    /** Only valid once {@link #accept} returned {@link State#COMPLETE}. */
    public byte[] takeData() {
        if (state != State.COMPLETE) {
            throw new IllegalStateException("upload not complete: " + state);
        }
        return data;
    }

    public long assignmentId() {
        return assignmentId;
    }

    public int declaredSize() {
        return declaredSize;
    }

    public State state() {
        return state;
    }

    public String failureReason() {
        return failure;
    }

    public static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 unavailable", e);
        }
    }

    public record Result(Reassembler reassembler, String error) {
        static Result ok(Reassembler r) {
            return new Result(r, null);
        }

        static Result error(String reason) {
            return new Result(null, reason);
        }

        public boolean isOk() {
            return reassembler != null;
        }
    }

    @Override
    public String toString() {
        return "Reassembler[" + assignmentId + " " + receivedCount + "/" + totalFragments + " " + state
                + (failure.isEmpty() ? "" : " (" + failure + ")") + " sha=" + Arrays.toString(Arrays.copyOf(expectedSha256, 4)) + "...]";
    }
}
