package com.cheter0410.rustgen;

import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Guard the injection itself, not just the runtime dispatch. Other mods may replace its target. */
public final class RustgenMixinPlugin implements IMixinConfigPlugin {
    static { Profiles.apply(); }
    private static final boolean OFF = "off".equalsIgnoreCase(System.getProperty("rustgen.mode", "native"));

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (OFF) {
            // -Drustgen.mode=off: leave every vanilla class untouched.
            return false;
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.OldBiomeMixin") ||
                mixinClassName.equals("com.cheter0410.rustgen.mixin.BlendingBiomeRowsAccess")) {
            return Boolean.getBoolean("rustgen.oldBiome") && StockFeatureScope.verified();
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.BorderTicksMixin")) {
            return Boolean.getBoolean("rustgen.borderTicks") && StockFeatureScope.verified();
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.OldChunkDistanceMixin")) {
            return Boolean.getBoolean("rustgen.oldChunkDistance") && StockFeatureScope.verified();
        }
        // These are independent explicit opt-ins, even in verify/off modes.
        // Both runtime bridges already reject every non-stock loader. Do not
        // install wrappers and per-span callbacks that can only decline.
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.CarvingMaskTraversalMixin")) {
            return Boolean.getBoolean("rustgen.carverMaskSpans") && StockFeatureScope.verified();
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.CarverMaterialSpanMixin")) {
            return (Boolean.getBoolean("rustgen.carverMaterials") ||
                Boolean.getBoolean("rustgen.carverOldChunkMaterials")) && StockFeatureScope.verified();
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.CarverNeighborsMixin")) {
            // A foreign transformation can change both the initializer
            // expression and the original live locals at this bytecode point.
            return Boolean.getBoolean("rustgen.carverNeighbors") && StockFeatureScope.verified();
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.OldBlendingDensityMixin")) {
            return Boolean.getBoolean("rustgen.oldBlendingDensity") && StockFeatureScope.verified();
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.OldBlendingColumnsMixin")) {
            return Boolean.getBoolean("rustgen.oldBlendingColumns") && StockFeatureScope.verified();
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.StarlightLightMixin")) {
            // On by default, only when a Starlight-based light engine is installed.
            var loader = FabricLoader.getInstance();
            return (Boolean.parseBoolean(System.getProperty("rustgen.starlight", "true")) || Boolean.getBoolean("rustgen.starlightVerify"))
                && (loader.isModLoaded("scalablelux") || loader.isModLoaded("starlight"));
        }
        if (mixinClassName.startsWith("com.cheter0410.rustgen.mixin.AntiXrayLean")) {
            // On by default, only when Anti-Xray is installed.
            return Boolean.parseBoolean(System.getProperty("rustgen.antiXrayLean", "true"))
                && FabricLoader.getInstance().isModLoaded("antixray");
        }
        if (mixinClassName.equals("com.cheter0410.rustgen.mixin.BiomeTemperatureMixin")) {
            // Both mods can replace getTemperature before @WrapOperation
            // discovers its cache-miss call site. Leave that method to them.
            var loader = FabricLoader.getInstance();
            return !loader.isModLoaded("lithium") && !loader.isModLoaded("modernfix");
        }
        return true;
    }

    @Override public void onLoad(String mixinPackage) { }
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) { }
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) { }
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) { }
}
