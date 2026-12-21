package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.FeatureFast;
import com.cheter0410.rustgen.OreFast;
import com.cheter0410.rustgen.OreTrace;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(OreFeature.class)
abstract class OreFeatureMixin {
	@Inject(method = "doPlace", at = @At("HEAD"), cancellable = true)
	private void wg$doPlace(WorldGenLevel level, RandomSource random, double x0, double x1, double z0, double z1, double y0, double y1,
			int xStart, int yStart, int zStart, int sizeXZ, int sizeY, CallbackInfoReturnable<Boolean> cir) {
		boolean trace = OreTrace.OUT != null && ((Object) this).getClass() == OreFeature.class;
		if (trace) {
			OreTrace.before(OreTrace.snapshot(level, xStart, yStart, zStart, sizeXZ, sizeY));
		}
		if (FeatureFast.ORE && ((Object) this).getClass() == OreFeature.class) {
			boolean result = OreFast.doPlace((AbstractOreFeature) (Object) this, level, random, x0, x1, z0, z1, y0, y1, xStart, yStart, zStart, sizeXZ, sizeY);
			if (trace) {
				OreTrace.after((AbstractOreFeature) (Object) this, level, x0, x1, z0, z1, y0, y1, xStart, yStart, zStart, sizeXZ, sizeY, result);
			}
			cir.setReturnValue(result);
		}
	}

	@Inject(method = "doPlace", at = @At("RETURN"))
	private void wg$traceVanilla(WorldGenLevel level, RandomSource random, double x0, double x1, double z0, double z1, double y0, double y1,
			int xStart, int yStart, int zStart, int sizeXZ, int sizeY, CallbackInfoReturnable<Boolean> cir) {
		if (OreTrace.OUT != null && ((Object) this).getClass() == OreFeature.class) {
			OreTrace.after((AbstractOreFeature) (Object) this, level, x0, x1, z0, z1, y0, y1, xStart, yStart, zStart, sizeXZ, sizeY, cir.getReturnValueZ());
		}
	}
}
