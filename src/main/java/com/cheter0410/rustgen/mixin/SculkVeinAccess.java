package com.cheter0410.rustgen.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.SculkSpreader;
import net.minecraft.world.level.block.SculkVeinBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(SculkVeinBlock.class)
public interface SculkVeinAccess {
	@Invoker("attemptPlaceSculk")
	boolean wg$place(SculkSpreader spreader, LevelAccessor level, BlockPos pos, RandomSource random);
}
