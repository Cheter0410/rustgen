package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeClayBands;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(MaterialSystem.class)
abstract class ClayBandsMixin {
	@WrapOperation(method = "<init>", at = @At(value = "INVOKE", target =
		"Lnet/minecraft/world/level/levelgen/material/MaterialSystem;generateBands(Lnet/minecraft/util/RandomSource;)[Lnet/minecraft/world/level/block/state/BlockState;"), require = 0)
	private BlockState[] wg$generateClayBands(RandomSource random, Operation<BlockState[]> original) {
		return NativeClayBands.route(random, original::call);
	}
}
