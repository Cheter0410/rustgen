package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.SculkSimulation;
import com.cheter0410.rustgen.SculkTrace;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.SculkPatchFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SculkPatchFeature.class)
abstract class SculkPatchMixin {
	// Keep vanilla's initial canSpreadFrom check.
	@Inject(method = "place", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/block/SculkSpreader;createWorldGenSpreader()Lnet/minecraft/world/level/block/SculkSpreader;"),
		cancellable = true)
	private void wg$patch(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
			CallbackInfoReturnable<Boolean> cir) {
		if (SculkTrace.OUT != null && level instanceof WorldGenRegion) SculkTrace.patch(origin);
		if (level instanceof WorldGenRegion region && SculkSimulation.run((SculkPatchFeature) (Object) this, region, origin, random)) {
			cir.setReturnValue(true);
		}
	}
}
