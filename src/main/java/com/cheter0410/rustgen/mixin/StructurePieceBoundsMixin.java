package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeStructurePieceBounds;
import java.util.Optional;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(StructurePiece.class)
abstract class StructurePieceBoundsMixin {
	@WrapOperation(method = "createBoundingBox", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/BoundingBox;encapsulatingBoxes(Ljava/lang/Iterable;)Ljava/util/Optional;"))
	private static Optional<BoundingBox> rustgen$pieceBounds(Iterable<BoundingBox> boxes, Operation<Optional<BoundingBox>> original) {
		if (NativeStructurePieceBounds.direct()) return NativeStructurePieceBounds.reduce(boxes, replayed -> original.call(replayed));
		if (!NativeStructurePieceBounds.verify()) return original.call(boxes);
		var window = new NativeStructurePieceBounds.Window();
		Optional<BoundingBox> result = original.call(window.observe(boxes));
		window.check(result);
		return result;
	}
}
