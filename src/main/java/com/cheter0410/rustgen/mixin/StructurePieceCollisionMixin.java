package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.cheter0410.rustgen.NativeStructurePieceCollision;
import com.cheter0410.rustgen.NativeStructurePieceCollision.Verification;
import java.util.List;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(StructurePiece.class)
abstract class StructurePieceCollisionMixin {
	@Inject(method = "findCollisionPiece", at = @At("HEAD"), cancellable = true)
	private static void rustgen$collision(List<StructurePiece> pieces, BoundingBox query,
			CallbackInfoReturnable<StructurePiece> ci, @Share("collision") LocalRef<Verification> verification) {
		boolean direct = NativeStructurePieceCollision.direct(), verify = NativeStructurePieceCollision.verify();
		if ((!direct && !verify) || !NativeStructurePieceCollision.eligible(pieces, query)) return;
		if (direct) ci.setReturnValue(NativeStructurePieceCollision.find(pieces, query));
		else verification.set(new Verification());
	}

	@WrapOperation(method = "findCollisionPiece", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/BoundingBox;intersects(Lnet/minecraft/world/level/levelgen/structure/BoundingBox;)Z"))
	private static boolean rustgen$collisionCheck(BoundingBox box, BoundingBox query, Operation<Boolean> original,
			@Local StructurePiece piece, @Share("collision") LocalRef<Verification> verification) {
		boolean hit = original.call(box, query);
		Verification observed = verification.get();
		if (observed != null) observed.observe(piece, box, query, hit);
		return hit;
	}

	@Inject(method = "findCollisionPiece", at = @At("RETURN"))
	private static void rustgen$collisionFinish(List<StructurePiece> pieces, BoundingBox query,
			CallbackInfoReturnable<StructurePiece> ci, @Share("collision") LocalRef<Verification> verification) {
		Verification observed = verification.get();
		if (observed != null) observed.check();
	}
}
