package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.cheter0410.rustgen.NativeStructureGroundHeight;
import com.cheter0410.rustgen.NativeStructureGroundHeight.Heights;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.ScatteredFeaturePiece;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ScatteredFeaturePiece.class)
abstract class ScatteredGroundHeightMixin {
	@Shadow protected int heightPosition;

	@Unique
	private BoundingBox rustgen$groundBox() {
		return ((StructurePieceCollisionAccess) (Object) this).rustgen$collisionBox();
	}

	@WrapMethod(method = "updateAverageGroundHeight")
	private boolean rustgen$average(LevelAccessor level, BoundingBox clip, int padding, Operation<Boolean> original) {
		if (!NativeStructureGroundHeight.direct() || heightPosition >= 0) return original.call(level,clip,padding);
		BoundingBox box = rustgen$groundBox();
		Heights readings = NativeStructureGroundHeight.heights(NativeStructureGroundHeight.AVERAGE, level, box, clip);
		if (readings == null) return original.call(level,clip,padding);
		return rustgen$reduceGround(level, box, clip, padding, readings);
	}

	@WrapMethod(method = "updateHeightPositionToLowestGroundHeight")
	private boolean rustgen$lowest(LevelAccessor level, int padding, Operation<Boolean> original) {
		if (!NativeStructureGroundHeight.direct() || heightPosition >= 0) return original.call(level,padding);
		BoundingBox box = rustgen$groundBox();
		Heights readings = NativeStructureGroundHeight.heights(NativeStructureGroundHeight.LOWEST, level, box, null);
		if (readings == null) return original.call(level,padding);
		readings.start(level.getMaxY() + 1);
		return rustgen$reduceGround(level, box, null, padding, readings);
	}

	@Unique
	private boolean rustgen$reduceGround(LevelAccessor level, BoundingBox box, BoundingBox clip, int padding, Heights readings) {
		var pos = new BlockPos.MutableBlockPos();
		for (int z = box.minZ(); z <= box.maxZ(); z++) {
			for (int x = box.minX(); x <= box.maxX(); x++) {
				pos.set(x, clip == null ? 0 : 64, z);
				if (clip == null || clip.isInside(pos)) {
					readings.add(level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,pos).getY());
				}
			}
		}
		if (readings.empty()) return false;
		heightPosition = readings.finish();
		box.move(0, heightPosition - box.minY() + padding, 0);
		return true;
	}

	@Inject(method = "updateAverageGroundHeight", at = @At("HEAD"))
	private void rustgen$watchAverage(LevelAccessor level, BoundingBox clip, int padding, CallbackInfoReturnable<Boolean> result,
			@Share("groundHeights") LocalRef<Heights> gathered) {
		if (NativeStructureGroundHeight.verify() && heightPosition < 0) {
			gathered.set(NativeStructureGroundHeight.heights(NativeStructureGroundHeight.AVERAGE,level,rustgen$groundBox(),clip));
		}
	}

	@Inject(method = "updateHeightPositionToLowestGroundHeight", at = @At("HEAD"))
	private void rustgen$watchLowest(LevelAccessor level, int padding, CallbackInfoReturnable<Boolean> result,
			@Share("groundHeights") LocalRef<Heights> gathered) {
		if (NativeStructureGroundHeight.verify() && heightPosition < 0) {
			gathered.set(NativeStructureGroundHeight.heights(NativeStructureGroundHeight.LOWEST,level,rustgen$groundBox(),null));
		}
	}

	@WrapOperation(method = "updateHeightPositionToLowestGroundHeight", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/LevelAccessor;getMaxY()I"))
	private int rustgen$observeCeiling(LevelAccessor level, Operation<Integer> original,
			@Share("groundHeights") LocalRef<Heights> gathered) {
		int max = original.call(level);
		Heights h = gathered.get();
		if (h != null) h.start(max + 1);
		return max;
	}

	@WrapOperation(method = {"updateAverageGroundHeight","updateHeightPositionToLowestGroundHeight"}, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/core/BlockPos;getY()I"))
	private int rustgen$observeHeight(BlockPos pos, Operation<Integer> original, @Share("groundHeights") LocalRef<Heights> gathered) {
		int y = original.call(pos);
		Heights h = gathered.get();
		if (h != null) h.add(y);
		return y;
	}

	@WrapOperation(method = {"updateAverageGroundHeight","updateHeightPositionToLowestGroundHeight"}, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/BoundingBox;move(III)Lnet/minecraft/world/level/levelgen/structure/BoundingBox;"))
	private BoundingBox rustgen$compareGroundMove(BoundingBox box, int x, int delta, int z, Operation<BoundingBox> original,
			@Local(argsOnly = true) int padding, @Share("groundHeights") LocalRef<Heights> gathered) {
		Heights h = gathered.get();
		if (h != null) h.check(heightPosition, box, padding, x, delta, z);
		return original.call(box,x,delta,z);
	}
}
