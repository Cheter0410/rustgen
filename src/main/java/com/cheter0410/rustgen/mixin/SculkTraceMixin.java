package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.SculkTrace;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.SculkSpreader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla side of SculkTrace: logs every cursor update that will act. */
@Mixin(SculkSpreader.ChargeCursor.class)
abstract class SculkTraceMixin {
	@Shadow private BlockPos pos;
	@Shadow private int charge;
	@Shadow private int updateDelay;
	@Shadow private int decayDelay;
	@Shadow private Set<Direction> facings;

	@Inject(method = "update", at = @At("HEAD"))
	private void wg$trace(LevelAccessor level, BlockPos origin, RandomSource random, SculkSpreader spreader, boolean spreadVeins, CallbackInfo ci) {
		if (SculkTrace.OUT == null || !(level instanceof WorldGenRegion) || charge <= 0 || updateDelay > 0) return;
		SculkTrace.step(pos, charge, decayDelay, facings);
	}
}
