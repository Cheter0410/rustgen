package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeStructureBoxOrientation;
import net.minecraft.core.Direction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BoundingBox.class)
abstract class BoundingBoxOrientationMixin {
	@Inject(method = "orientBox", at = @At("HEAD"), cancellable = true)
	private static void rustgen$orient(int x, int y, int z, int dx, int dy, int dz,
			int sx, int sy, int sz, Direction dir, CallbackInfoReturnable<BoundingBox> ci) {
		if (!NativeStructureBoxOrientation.direct()) return;
		BoundingBox box = NativeStructureBoxOrientation.box(NativeStructureBoxOrientation.ORIENT, dir, x, y, z, dx, dy, dz, sx, sy, sz);
		if (box != null) ci.setReturnValue(box);
	}

	@Inject(method = "orientBox", at = @At("RETURN"))
	private static void rustgen$verifyOrient(int x, int y, int z, int dx, int dy, int dz,
			int sx, int sy, int sz, Direction dir, CallbackInfoReturnable<BoundingBox> ci) {
		if (NativeStructureBoxOrientation.verify()) {
			NativeStructureBoxOrientation.check(NativeStructureBoxOrientation.ORIENT, dir, ci.getReturnValue(), x, y, z, dx, dy, dz, sx, sy, sz);
		}
	}
}
