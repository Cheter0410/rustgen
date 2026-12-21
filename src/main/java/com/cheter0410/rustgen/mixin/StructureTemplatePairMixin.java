package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeStructureTemplatePair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(StructureTemplate.class)
abstract class StructureTemplatePairMixin {
	@Inject(method = "getBoundingBox(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Rotation;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Mirror;Lnet/minecraft/core/Vec3i;)Lnet/minecraft/world/level/levelgen/structure/BoundingBox;",
		at = @At("HEAD"), cancellable = true)
	private static void rustgen$templateBounds(BlockPos origin, Rotation rotation, BlockPos pivot, Mirror mirror, Vec3i size,
			CallbackInfoReturnable<BoundingBox> ci) {
		if (!NativeStructureTemplatePair.direct()) return;
		BoundingBox box = NativeStructureTemplatePair.bounds(origin, rotation, pivot, mirror, size);
		if (box != null) ci.setReturnValue(box);
	}

	@Inject(method = "getBoundingBox(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Rotation;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Mirror;Lnet/minecraft/core/Vec3i;)Lnet/minecraft/world/level/levelgen/structure/BoundingBox;",
		at = @At("RETURN"))
	private static void rustgen$verifyTemplateBounds(BlockPos origin, Rotation rotation, BlockPos pivot, Mirror mirror, Vec3i size,
			CallbackInfoReturnable<BoundingBox> ci) {
		if (NativeStructureTemplatePair.verify()) {
			NativeStructureTemplatePair.checkBounds(ci.getReturnValue(), origin, rotation, pivot, mirror, size);
		}
	}

	@Inject(method = "calculateConnectedPosition", at = @At("HEAD"), cancellable = true)
	private void rustgen$templateConnectors(StructurePlaceSettings a, BlockPos pa, StructurePlaceSettings b, BlockPos pb,
			CallbackInfoReturnable<BlockPos> ci) {
		if (!NativeStructureTemplatePair.direct() || ((Object) this).getClass() != StructureTemplate.class) return;
		BlockPos connected = NativeStructureTemplatePair.connectors(a, pa, b, pb);
		if (connected != null) ci.setReturnValue(connected);
	}

	@Inject(method = "calculateConnectedPosition", at = @At("RETURN"))
	private void rustgen$verifyTemplateConnectors(StructurePlaceSettings a, BlockPos pa, StructurePlaceSettings b, BlockPos pb,
			CallbackInfoReturnable<BlockPos> ci) {
		if (NativeStructureTemplatePair.verify() && ((Object) this).getClass() == StructureTemplate.class) {
			NativeStructureTemplatePair.checkConnectors(ci.getReturnValue(), a, pa, b, pb);
		}
	}
}
