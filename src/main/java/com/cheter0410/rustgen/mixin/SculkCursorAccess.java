package com.cheter0410.rustgen.mixin;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.SculkSpreader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(SculkSpreader.ChargeCursor.class)
public interface SculkCursorAccess {
	@Accessor("NON_CORNER_NEIGHBOURS")
	static ObjectArrayList<Vec3i> wg$offsets() { throw new AssertionError(); }

	@Invoker("isMovementUnobstructed")
	static boolean wg$open(LevelAccessor level, BlockPos from, BlockPos to) { throw new AssertionError(); }

	@Invoker("getValidMovementPos")
	static BlockPos wg$move(LevelAccessor level, BlockPos pos, RandomSource random, BlockPos origin, SculkSpreader spreader) {
		throw new AssertionError();
	}
}
