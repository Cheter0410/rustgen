package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeStructureReferences;
import com.cheter0410.rustgen.NativeStructureReferences.Plan;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ChunkGenerator.class)
abstract class StructureReferencesMixin {
	@Unique private static final ThreadLocal<Plan> rustgen$referenceVerify = new ThreadLocal<>();

	@WrapMethod(method = "createReferences")
	private void rustgen$references(WorldGenLevel level, StructureManager manager, ChunkAccess chunk, Operation<Void> original) {
		boolean direct = NativeStructureReferences.direct();
		boolean verify = NativeStructureReferences.verify();
		if (!direct && !verify) {
			original.call(level, manager, chunk);
			return;
		}
		boolean eligible = NativeStructureReferences.eligible(this, level, manager, chunk);
		Plan plan = eligible ? NativeStructureReferences.plan(chunk) : null;
		if (direct && plan != null) {
			NativeStructureReferences.apply(plan, level, manager, chunk);
			return;
		}
		if (!verify) {
			original.call(level, manager, chunk);
			return;
		}
		// A nested call uses its own plan (or no plan), never the caller's cursor.
		Plan previous = rustgen$referenceVerify.get();
		rustgen$referenceVerify.set(plan);
		try {
			original.call(level, manager, chunk);
			if (plan != null) NativeStructureReferences.checkComplete(plan);
		} finally {
			if (previous == null) rustgen$referenceVerify.remove();
			else rustgen$referenceVerify.set(previous);
		}
	}

	@WrapOperation(method = "createReferences", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/WorldGenLevel;getChunk(II)Lnet/minecraft/world/level/chunk/ChunkAccess;"))
	private ChunkAccess rustgen$referenceVisit(WorldGenLevel level, int x, int z, Operation<ChunkAccess> original) {
		if (NativeStructureReferences.verify()) {
			Plan plan = rustgen$referenceVerify.get();
			if (plan != null) NativeStructureReferences.checkVisit(plan, x, z);
		}
		return original.call(level, x, z);
	}

	@WrapOperation(method = "createReferences", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/BoundingBox;intersects(IIII)Z"))
	private boolean rustgen$referenceBounds(BoundingBox box, int minX, int minZ, int maxX, int maxZ, Operation<Boolean> original) {
		boolean intersects = original.call(box, minX, minZ, maxX, maxZ);
		if (NativeStructureReferences.verify()) {
			Plan plan = rustgen$referenceVerify.get();
			if (plan != null) NativeStructureReferences.checkBounds(plan, intersects, box, minX, minZ, maxX, maxZ);
		}
		return intersects;
	}
}
