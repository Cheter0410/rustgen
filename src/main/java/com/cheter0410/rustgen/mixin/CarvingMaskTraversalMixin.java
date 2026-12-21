package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.cheter0410.rustgen.NativeCarvingMaskTraversal;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class CarvingMaskTraversalMixin {
	@WrapOperation(method = "applyCarvingMask", at = @At(value = "INVOKE", target =
		"Lnet/minecraft/world/level/chunk/CarvingMask;visit(Lnet/minecraft/world/level/chunk/CarvingMask$Visitor;)V"))
	private void rustgen$maskSpans(CarvingMask mask, CarvingMask.Visitor visitor, Operation<Void> original,
		@Local(argsOnly = true) CarvingMask.Filter filter) {
		if (!NativeCarvingMaskTraversal.visit(mask, visitor, filter)) {
			original.call(mask, visitor);
		}
	}
}
