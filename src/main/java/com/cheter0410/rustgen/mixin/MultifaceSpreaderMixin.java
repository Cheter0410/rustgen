package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.SculkPlan;
import com.cheter0410.rustgen.SculkSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.MultifaceSpreader;
import net.minecraft.world.level.block.SculkVeinBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MultifaceSpreader.class)
abstract class MultifaceSpreaderMixin {
	@Shadow @Final private MultifaceSpreader.SpreadConfig config;

	@Inject(method = "spreadAll", at = @At("HEAD"), cancellable = true)
	private void wg$spread(BlockState state, LevelAccessor level, BlockPos origin, boolean mark, CallbackInfoReturnable<Long> cir) {
		if (!(level instanceof WorldGenRegion region) || SculkPlan.PLANS == null) return;
		SculkVeinBlock vein = (SculkVeinBlock) Blocks.SCULK_VEIN;
		MultifaceSpreader self = (MultifaceSpreader) (Object) this;
		boolean same = self == vein.getSameSpaceSpreader();
		if (!same && self != vein.getSpreader()) return;
		int mask = 64;
		if (!config.isOtherBlockValidAsSource(state)) {
			mask = 0;
			for (Direction d : SculkPlan.DIRECTIONS) if (config.hasFace(state, d)) mask |= 1 << d.ordinal();
		}
		SculkPlan.record();
		int[] plan = SculkPlan.PLANS[mask];
		long[] reject = SculkPlan.REJECT[mask];
		long blocked = !same && plan.length >= 12 ? SculkSimulation.exclusions(region, origin) : 0;
		int failedFaces = 0;
		long placed = 0;
		for (int i = 0; i < plan.length; i += 3) {
			for (int j = i; j < i + (same ? 1 : 3); j++) {
				// SAME_POSITION has only six possible targets. A failed
				// predicate stays false until a placement can change the world.
				int face = j == i ? 1 << plan[j] : 0;
				if ((failedFaces & face) != 0 || (blocked & reject[j]) != 0) {
					if (SculkPlan.VERIFY && config.canSpreadInto(level, origin, SculkPlan.target(origin, plan[j]))) {
						throw new IllegalStateException("sculk spread MISMATCH at " + origin);
					}
					continue;
				}
				var target = SculkPlan.target(origin, plan[j]);
				if (config.canSpreadInto(level, origin, target)) {
					blocked = 0;
					failedFaces = 0;
					if (self.spreadToFace(level, target, mark).isPresent()) placed++;
					break;
				}
				failedFaces |= face;
			}
		}
		cir.setReturnValue(placed);
	}
}
