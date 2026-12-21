package com.cheter0410.rustgen;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;

/** Elide overwritten state changes only for the detached local RNG allocated by generateCarvers. */
final class OwnedCarverSeedCommit {
    private static final String C2ME_TYPE =
        "com.ishland.c2me.opts.worldgen.general.common.random_instances.SimplifiedAtomicSimpleRandom";
    private static final String C2ME_SHA256 = "f1f048b5967f7a49b498b4afecb9eb21e88c4872f8d748490ef327293eb2f950";

    private record Access(VarHandle source, VarHandle count, Class<?> delegate) { }

    private static final class AccessHolder {
        private static final Access ACCESS = bind();
    }

    private OwnedCarverSeedCommit() { }

    private static Access bind() {
        try {
            Class<?> delegate;
            if (StockFeatureScope.verified()) {
                delegate = LegacyRandomSource.class;
            } else {
                delegate = checkedC2me();
                if (delegate == null) return null;
            }
            var lookup = MethodHandles.privateLookupIn(WorldgenRandom.class, MethodHandles.lookup());
            return new Access(lookup.findVarHandle(WorldgenRandom.class, "randomSource", RandomSource.class),
                lookup.findVarHandle(WorldgenRandom.class, "count", int.class), delegate);
        } catch (ReflectiveOperationException | GeneralSecurityException | IOException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private static Class<?> checkedC2me() throws ReflectiveOperationException, GeneralSecurityException, IOException {
        var loader = FabricLoader.getInstance();
        var roots = new HashMap<String, String>();
        for (var container : loader.getAllMods()) {
            if (container.getContainingMod().isPresent()) continue;
            var meta = container.getMetadata();
            roots.put(meta.getId(), meta.getVersion().getFriendlyString());
        }
        // Loader-provided MixinExtras may be reported separately or nested.
        var extras = loader.getModContainer("mixinextras").orElseThrow();
        if (!"0.5.5".equals(extras.getMetadata().getVersion().getFriendlyString())) return null;
        roots.remove("mixinextras");
        if (!roots.equals(Map.ofEntries(
                Map.entry("minecraft", "26.3"), Map.entry("java", "25"), Map.entry("fabricloader", "0.20.1"),
                Map.entry("rustgen", "0.1.0"), Map.entry("fabric-api", "0.167.0+26.3"),
                Map.entry("c2me", "0.4.2-alpha.0.126+26.3"), Map.entry("lithium", "0.26.4+mc26.3"),
                Map.entry("modernfix", "5.27.20-build.2"), Map.entry("ferritecore", "9.0.0"),
                Map.entry("scalablelux", "0.3.0-alpha.0.7+26.3"), Map.entry("servercore", "1.5.20+26.3"),
                Map.entry("vmp", "0.2.0+beta.7.238+26.3"), Map.entry("krypton", "0.3.2"),
                Map.entry("ksyxis", "1.4.6"), Map.entry("clumps", "26.3.2"), Map.entry("chunky", "1.5.66")))) return null;
        var type = Class.forName(C2ME_TYPE, false, OwnedCarverSeedCommit.class.getClassLoader());
        if (type.getSuperclass() != LegacyRandomSource.class) return null;
        try (var resource = type.getResourceAsStream("SimplifiedAtomicSimpleRandom.class")) {
            if (resource == null) return null;
            var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(resource.readAllBytes()));
            return C2ME_SHA256.equals(hash) ? type : null;
        }
    }

    static boolean apply(WorldgenRandom rng, long finalSeed) {
        var access = AccessHolder.ACCESS;
        if (access == null || rng.getClass() != WorldgenRandom.class) return false;
        var original = (RandomSource) access.source.get(rng);
        if (original == null || original.getClass() != access.delegate) return false;

        // The generator-local RNG has no observer between these steps.
        // The final virtual reseed retains the exact state and the delegate's
        // Gaussian policy (Legacy clears its cache; pinned C2ME does not).
        // Do not fall back after the original four logical draws are counted.
        int count = (int) access.count.get(rng);
        access.count.set(rng, count + 4);
        rng.setSeed(finalSeed);
        return true;
    }
}
