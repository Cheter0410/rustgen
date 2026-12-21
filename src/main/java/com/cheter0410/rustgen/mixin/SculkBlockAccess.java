package com.cheter0410.rustgen.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.SculkBlock;
import net.minecraft.world.level.block.SculkSpreader;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(SculkBlock.class)
public interface SculkBlockAccess {
	@Invoker("canPlaceGrowth")
	static boolean wg$canGrow(LevelAccessor level, BlockPos pos) { throw new AssertionError(); }

	@Invoker("getDecayPenalty")
	static int wg$penalty(SculkSpreader spreader, BlockPos pos, BlockPos origin, int charge) { throw new AssertionError(); }

	@Invoker("getRandomGrowthState")
	BlockState wg$growth(LevelAccessor level, BlockPos pos, RandomSource random, boolean worldgen);
}
