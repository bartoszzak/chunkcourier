package dev.bartoszzak.chunkcourier.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Config for both sides, loaded from {@code config/chunkcourier.json}. Written
 * with defaults on first run. All values are clamped to sane ranges on load so
 * a hand-edited file cannot produce a nonsensical delegation setup.
 */
public final class CourierConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("chunkcourier");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final String MODE_RACE = "race";
    public static final String MODE_STRICT = "strict";

    public boolean enabled = true;
    public String mode = MODE_RACE;
    public int graceMs = 500;
    public int timeoutMs = 3000;
    public int maxConcurrentPerClient = 4;
    public int maxUploadBytes = 4 * 1024 * 1024;
    public double verifySampleRate = 0.0;
    public boolean debugLogging = false;

    public boolean raceMode() {
        return !MODE_STRICT.equals(mode);
    }

    /** Cap for the inflated (uncompressed NBT) blob, derived from the transport cap. */
    public int maxUncompressedBytes() {
        return Math.min(64 * 1024 * 1024, maxUploadBytes * 4);
    }

    public static CourierConfig load(Path path) {
        CourierConfig config = new CourierConfig();
        if (Files.exists(path)) {
            try {
                config = GSON.fromJson(Files.readString(path), CourierConfig.class);
                if (config == null) {
                    config = new CourierConfig();
                }
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("[chunkcourier] could not read {}, using defaults: {}", path, e.toString());
                config = new CourierConfig();
            }
        } else {
            try {
                Files.createDirectories(path.getParent());
                Files.writeString(path, GSON.toJson(config));
            } catch (IOException e) {
                LOGGER.warn("[chunkcourier] could not write default config {}: {}", path, e.toString());
            }
        }
        config.clamp();
        return config;
    }

    private void clamp() {
        if (!MODE_RACE.equals(mode) && !MODE_STRICT.equals(mode)) {
            LOGGER.warn("[chunkcourier] unknown mode '{}', falling back to '{}'", mode, MODE_RACE);
            mode = MODE_RACE;
        }
        graceMs = Math.max(50, Math.min(graceMs, 60_000));
        timeoutMs = Math.max(graceMs, Math.min(timeoutMs, 300_000));
        maxConcurrentPerClient = Math.max(1, Math.min(maxConcurrentPerClient, 64));
        maxUploadBytes = Math.max(64 * 1024, Math.min(maxUploadBytes, 32 * 1024 * 1024));
        verifySampleRate = Math.max(0.0, Math.min(verifySampleRate, 1.0));
    }
}
