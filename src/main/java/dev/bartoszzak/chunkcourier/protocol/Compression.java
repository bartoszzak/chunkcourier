package dev.bartoszzak.chunkcourier.protocol;

import java.io.ByteArrayOutputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** Deflate/inflate for upload blobs. The inflater enforces a hard output cap. */
public final class Compression {
    private Compression() {
    }

    /** Speed-leaning level: uploads race a deadline, and NBT deflates well regardless. */
    private static final int DEFLATE_LEVEL = 4;

    public static byte[] deflate(byte[] data) {
        Deflater deflater = new Deflater(DEFLATE_LEVEL);
        try {
            deflater.setInput(data);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, data.length / 4));
            byte[] buffer = new byte[16 * 1024];
            while (!deflater.finished()) {
                out.write(buffer, 0, deflater.deflate(buffer));
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    public record InflateResult(byte[] data, String error) {
        public boolean isOk() {
            return data != null;
        }
    }

    /**
     * Inflates hostile input. Fails when output exceeds {@code declaredSize}
     * (zip-bomb guard) or ends up smaller than declared (misdeclaration), so a
     * success returns exactly {@code declaredSize} bytes.
     */
    public static InflateResult inflate(byte[] compressed, int declaredSize) {
        if (declaredSize < 0) {
            return new InflateResult(null, "negative declared size");
        }
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            byte[] out = new byte[declaredSize];
            int written = 0;
            while (!inflater.finished()) {
                if (inflater.needsInput() && written < declaredSize) {
                    return new InflateResult(null, "truncated deflate stream");
                }
                int n = inflater.inflate(out, written, declaredSize - written);
                written += n;
                if (written == declaredSize && !inflater.finished()) {
                    // one probe byte decides between exact fit and overflow
                    byte[] probe = new byte[1];
                    if (inflater.inflate(probe, 0, 1) > 0 || !inflater.finished()) {
                        return new InflateResult(null, "inflated size exceeds declared " + declaredSize);
                    }
                }
                if (n == 0 && !inflater.finished() && inflater.needsDictionary()) {
                    return new InflateResult(null, "deflate stream needs dictionary");
                }
            }
            if (written != declaredSize) {
                return new InflateResult(null, "inflated " + written + " bytes, declared " + declaredSize);
            }
            return new InflateResult(out, null);
        } catch (DataFormatException e) {
            return new InflateResult(null, "malformed deflate stream");
        } finally {
            inflater.end();
        }
    }
}
