package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeStructureBoxOrientation;
import net.minecraft.core.Direction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(StructurePiece.class)
abstract class StructurePieceOrientationMixin {
	@Inject(method = "makeBoundingBox", at = @At("HEAD"), cancellable = true)
	private static void rustgen$makeBox(int x, int y, int z, Direction dir, int sx, int sy, int sz,
			CallbackInfoReturnable<BoundingBox> ci) {
		if (!NativeStructureBoxOrientation.direct()) return;
		BoundingBox box = NativeStructureBoxOrientation.box(NativeStructureBoxOrientation.MAKE, dir, x, y, z, 0, 0, 0, sx, sy, sz);
		if (box != null) ci.setReturnValue(box);
	}

	@Inject(method = "makeBoundingBox", at = @At("RETURN"))
	private static void rustgen$verifyMakeBox(int x, int y, int z, Direction dir, int sx, int sy, int sz,
			CallbackInfoReturnable<BoundingBox> ci) {
		if (NativeStructureBoxOrientation.verify()) {
			NativeStructureBoxOrientation.check(NativeStructureBoxOrientation.MAKE, dir, ci.getReturnValue(), x, y, z, 0, 0, 0, sx, sy, sz);
		}
	}
}
