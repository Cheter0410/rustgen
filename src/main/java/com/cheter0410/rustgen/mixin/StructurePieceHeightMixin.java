package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.cheter0410.rustgen.NativeStructurePieceHeight;
import com.cheter0410.rustgen.NativeStructurePieceHeight.Draw;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(StructurePiecesBuilder.class)
abstract class StructurePieceHeightMixin {
	@WrapMethod(method = "moveBelowSeaLevel")
	private int rustgen$belowSea(int sea, int floor, RandomSource rng, int padding, Operation<Integer> original) {
		StructurePiecesBuilder builder = (StructurePiecesBuilder) (Object) this;
		if (!NativeStructurePieceHeight.direct() || builder.getClass() != StructurePiecesBuilder.class) {
			return original.call(sea, floor, rng, padding);
		}
		int delta = NativeStructurePieceHeight.shift(NativeStructurePieceHeight.BELOW_SEA, sea, floor, padding, builder.getBoundingBox(), rng);
		builder.offsetPiecesVertically(delta);
		return delta;
	}

	@WrapMethod(method = "moveInsideHeights")
	private void rustgen$insideHeights(RandomSource rng, int min, int max, Operation<Void> original) {
		StructurePiecesBuilder builder = (StructurePiecesBuilder) (Object) this;
		if (!NativeStructurePieceHeight.direct() || builder.getClass() != StructurePiecesBuilder.class) {
			original.call(rng, min, max);
			return;
		}
		int delta = NativeStructurePieceHeight.shift(NativeStructurePieceHeight.INSIDE_RANGE, min, max, 0, builder.getBoundingBox(), rng);
		builder.offsetPiecesVertically(delta);
	}

	@WrapOperation(method = {"moveBelowSeaLevel", "moveInsideHeights"}, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/util/RandomSource;nextInt(I)I"))
	private int rustgen$heightDraw(RandomSource rng, int bound, Operation<Integer> original,
			@Share("heightDraw") LocalRef<Draw> draw) {
		int value = original.call(rng, bound);
		if (NativeStructurePieceHeight.verify() && ((Object) this).getClass() == StructurePiecesBuilder.class) {
			draw.set(new Draw(bound, value));
		}
		return value;
	}

	@WrapOperation(method = "moveBelowSeaLevel", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/pieces/StructurePiecesBuilder;offsetPiecesVertically(I)V"))
	private void rustgen$verifyBelowSea(StructurePiecesBuilder builder, int delta, Operation<Void> original,
			@Local(argsOnly = true, ordinal = 0) int sea, @Local(argsOnly = true, ordinal = 1) int floor,
			@Local(argsOnly = true, ordinal = 2) int padding, @Local BoundingBox box,
			@Share("heightDraw") LocalRef<Draw> draw) {
		if (NativeStructurePieceHeight.verify() && builder.getClass() == StructurePiecesBuilder.class) {
			NativeStructurePieceHeight.check(NativeStructurePieceHeight.BELOW_SEA, sea, floor, padding, box, draw.get(), delta);
		}
		original.call(builder, delta);
	}

	@WrapOperation(method = "moveInsideHeights", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/pieces/StructurePiecesBuilder;offsetPiecesVertically(I)V"))
	private void rustgen$verifyInsideHeights(StructurePiecesBuilder builder, int delta, Operation<Void> original,
			@Local(argsOnly = true, ordinal = 0) int min, @Local(argsOnly = true, ordinal = 1) int max,
			@Local BoundingBox box, @Share("heightDraw") LocalRef<Draw> draw) {
		if (NativeStructurePieceHeight.verify() && builder.getClass() == StructurePiecesBuilder.class) {
			NativeStructurePieceHeight.check(NativeStructurePieceHeight.INSIDE_RANGE, min, max, 0, box, draw.get(), delta);
		}
		original.call(builder, delta);
	}
}
