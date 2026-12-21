package com.cheter0410.rustgen;

import com.google.common.collect.ImmutableList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import net.fabricmc.loader.api.FabricLoader;

/** Preconditions shared by opt-in runtime replacements for stock 26.3 features. */
final class StockFeatureScope {
    private StockFeatureScope() { }

    static boolean verified() { return Scope.VERIFIED; }

    /** Unset switches change only inside the pinned vanilla-safe Fabric profile. */
    static boolean defaultsActive() {
        return Boolean.parseBoolean(System.getProperty("rustgen.stockDefaults", "true"))
            && "native".equalsIgnoreCase(System.getProperty("rustgen.mode", "native")) && verified();
    }

    static boolean enabled(String name) {
        String override = System.getProperty(name);
        return override == null ? defaultsActive() : Boolean.parseBoolean(override);
    }

    static boolean immutable(List<?> entries) {
        if (entries == null) return false;
        Class<?> type = entries.getClass();
        return type == List.of().getClass() || type == List.of(Boolean.TRUE).getClass()
            || entries instanceof ImmutableList<?>;
    }

    private static final class Scope {
        static final boolean VERIFIED = compatibleLoader();

        private static boolean compatibleLoader() {
            try {
                var loader = FabricLoader.getInstance();
                var ids = loader.getAllMods().stream().map(m -> m.getMetadata().getId()).collect(Collectors.toSet());
                return ids.equals(Set.of("fabricloader", "java", "minecraft", "rustgen", "mixinextras"))
                    && version(loader, "minecraft", "26.3") && version(loader, "fabricloader", "0.20.1")
                    && version(loader, "mixinextras", "0.5.5");
            } catch (RuntimeException | LinkageError unverified) {
                return false;
            }
        }

        private static boolean version(FabricLoader loader, String id, String expected) {
            return loader.getModContainer(id).map(m -> expected.equals(m.getMetadata().getVersion().getFriendlyString())).orElse(false);
        }
    }

}
