package dev.bartoszzak.chunkcourier.hash;

import com.mojang.serialization.Codec;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.minecraft.SharedConstants;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.dimension.LevelStem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static dev.bartoszzak.chunkcourier.protocol.ProtocolConstants.PROTOCOL_VERSION;

/**
 * The determinism gate. Two generation stacks are considered equivalent iff
 * this hash matches: same game/data version, same opted-in worldgen mods, and
 * byte-identical worldgen data registries + dimension stems (canonically
 * encoded via their own codecs, so datapack *content* is what matters, not
 * pack ids). See DESIGN.md §7, including the documented blind spots
 * (structure template .nbt files, mods that do not opt in).
 */
public final class GenStackHash {
    private static final Logger LOGGER = LoggerFactory.getLogger("chunkcourier");

    /** fabric.mod.json custom key worldgen-affecting mods set to true to join the hash. */
    public static final String WORLDGEN_OPT_IN_KEY = "chunkcourier:worldgen";

    /** The subset of {@link RegistryDataLoader#WORLDGEN_REGISTRIES} that feeds terrain generation. */
    private static final Set<ResourceKey<? extends Registry<?>>> HASHED_REGISTRIES = Set.of(
            Registries.DIMENSION_TYPE, Registries.BIOME, Registries.CONFIGURED_CARVER,
            Registries.CONFIGURED_FEATURE, Registries.PLACED_FEATURE, Registries.STRUCTURE,
            Registries.STRUCTURE_SET, Registries.PROCESSOR_LIST, Registries.TEMPLATE_POOL,
            Registries.NOISE_SETTINGS, Registries.NOISE, Registries.DENSITY_FUNCTION,
            Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST, Registries.WORLD_PRESET,
            Registries.FLAT_LEVEL_GENERATOR_PRESET);

    private GenStackHash() {
    }

    /**
     * @param registryAccess a datapack-complete registry access (server: the live one;
     *                       client: from the shadow bootstrap)
     * @param stems          the dimension stems to gate on (server: its baked
     *                       LEVEL_STEM registry contents; client: the candidate
     *                       preset's {@code WorldDimensions.dimensions()} map)
     */
    public static byte[] compute(RegistryAccess registryAccess, Map<ResourceKey<LevelStem>, LevelStem> stems) {
        MessageDigest digest = NbtCanonicalizer.newSha256();
        try (DataOutputStream out = new DataOutputStream(
                new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
            out.writeUTF(SharedConstants.getCurrentVersion().name());
            out.writeInt(SharedConstants.getCurrentVersion().dataVersion().version());
            out.writeInt(PROTOCOL_VERSION);

            for (String mod : optInWorldgenMods()) {
                out.writeUTF(mod);
            }

            RegistryOps<Tag> ops = RegistryOps.create(NbtOps.INSTANCE, registryAccess);
            for (RegistryDataLoader.RegistryData<?> data : RegistryDataLoader.WORLDGEN_REGISTRIES) {
                if (HASHED_REGISTRIES.contains(data.key())) {
                    hashRegistry(data, registryAccess, ops, out);
                }
            }

            List<ResourceKey<LevelStem>> stemKeys = new ArrayList<>(stems.keySet());
            stemKeys.sort(Comparator.comparing(ResourceKey::identifier));
            out.writeInt(stemKeys.size());
            for (ResourceKey<LevelStem> key : stemKeys) {
                out.writeUTF(key.identifier().toString());
                encodeEntry(LevelStem.CODEC, stems.get(key), ops, out, "level_stem", key.identifier());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e); // null sink cannot actually throw
        }
        return digest.digest();
    }

    private static <T> void hashRegistry(RegistryDataLoader.RegistryData<T> data, RegistryAccess registryAccess,
                                         RegistryOps<Tag> ops, DataOutputStream out) throws IOException {
        Optional<Registry<T>> registry = registryAccess.lookup(data.key());
        out.writeUTF(data.key().identifier().toString());
        if (registry.isEmpty()) {
            out.writeUTF("<absent>");
            return;
        }
        hashEntries(registry.get(), data.elementCodec(), ops, out, data.key().identifier().toString());
    }

    private static <T> void hashEntries(Registry<T> registry, Codec<T> codec, RegistryOps<Tag> ops,
                                        DataOutputStream out, String label) throws IOException {
        List<Identifier> ids = new ArrayList<>(registry.keySet());
        ids.sort(Identifier::compareTo);
        out.writeInt(ids.size());
        for (Identifier id : ids) {
            out.writeUTF(id.toString());
            encodeEntry(codec, registry.getValue(id), ops, out, label, id);
        }
    }

    private static <T> void encodeEntry(Codec<T> codec, T value, RegistryOps<Tag> ops,
                                        DataOutputStream out, String label, Identifier id) throws IOException {
        var result = codec.encodeStart(ops, value);
        Optional<Tag> tag = result.result();
        if (tag.isPresent()) {
            NbtCanonicalizer.writeCanonical(tag.get(), out);
        } else {
            // Both sides hit the same encode failure for the same content, so
            // hashing a marker keeps the comparison meaningful.
            out.writeUTF("<unencodable>");
            LOGGER.debug("[chunkcourier] genstack hash: could not encode {} {}: {}", label, id,
                    result.error().map(Object::toString).orElse("?"));
        }
    }

    /** Sorted {@code id@version} of every mod that opted into the worldgen hash. */
    public static List<String> optInWorldgenMods() {
        List<String> mods = new ArrayList<>();
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            CustomValue value = mod.getMetadata().getCustomValue(WORLDGEN_OPT_IN_KEY);
            if (value != null && value.getType() == CustomValue.CvType.BOOLEAN && value.getAsBoolean()) {
                mods.add(mod.getMetadata().getId() + "@" + mod.getMetadata().getVersion().getFriendlyString());
            }
        }
        mods.sort(String::compareTo);
        return mods;
    }
}
