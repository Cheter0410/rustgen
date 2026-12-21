package com.cheter0410.rustgen.mixin;

import com.google.common.base.Stopwatch;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.cheter0410.rustgen.NativeStructureRings;
import com.cheter0410.rustgen.NativeStructureRings.Plan;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.util.RandomSource;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkGeneratorStructureState.class)
abstract class StructureRingsMixin {
	@Shadow @Final private long concentricRingsSeed;

	@Shadow
	private ChunkPos lambda$generateRingPositions$0(int x, int z, HolderSet<Biome> preferred, RandomSource fork) {
		throw new AssertionError();
	}

	@Shadow
	private static List<ChunkPos> lambda$generateRingPositions$1(Stopwatch watch, Holder<StructureSet> set, List<ChunkPos> positions) {
		throw new AssertionError();
	}

	@Inject(method = "generateRingPositions", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/util/RandomSource;setSeed(J)V", shift = At.Shift.AFTER), cancellable = true)
	private void rustgen$ringPlan(Holder<StructureSet> set, ConcentricRingsStructurePlacement placement,
			CallbackInfoReturnable<CompletableFuture<List<ChunkPos>>> result, @Local Stopwatch watch,
			@Local List<CompletableFuture<ChunkPos>> work, @Local HolderSet<Biome> preferred,
			@Local RandomSource original, @Share("ringPlan") LocalRef<Plan> verification,
			@Share("ringParent") LocalRef<RandomSource> parent) {
		boolean direct = NativeStructureRings.direct();
		boolean verify = NativeStructureRings.verify();
		if ((!direct && !verify) || ((Object) this).getClass() != ChunkGeneratorStructureState.class
				|| placement.getClass() != ConcentricRingsStructurePlacement.class
				|| original.getClass() != LegacyRandomSource.class) return;
		var originalSeed = ((StructureRingRngAccess) original).rustgen$ringSeed();
		Plan plan = NativeStructureRings.plan(concentricRingsSeed, originalSeed.get(),
			placement.distance(), placement.spread(), placement.count());
		if (plan == null) return;
		if (verify) {
			verification.set(plan);
			parent.set(original);
			return;
		}
		for (int i = 0; i < plan.count(); i++) {
			// Keep the original JVM trig/round operations, including ties.
			double angle = plan.angle(i), distance = plan.distance(i);
			int x = (int) Math.round(Math.cos(angle) * distance);
			int z = (int) Math.round(Math.sin(angle) * distance);
			RandomSource fork = new LegacyRandomSource(plan.childSeed(i));
			work.add(CompletableFuture.supplyAsync(
				() -> lambda$generateRingPositions$0(x, z, preferred, fork),
				Util.backgroundExecutor().forName("structureRings")));
		}
		// The parent is private to the original loop; every submitted search
		// has its own child. Leave the local parent at the same final LCG state.
		originalSeed.set(plan.finalParentSeed());
		result.setReturnValue(Util.sequence(work).thenApply(positions -> lambda$generateRingPositions$1(watch, set, positions)));
	}

	@WrapOperation(method = "generateRingPositions", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/util/RandomSource;fork()Lnet/minecraft/util/RandomSource;"))
	private RandomSource rustgen$verifyRingFork(RandomSource rng, Operation<RandomSource> original,
			@Local(index = 10) double angle, @Local(index = 15) double distance,
			@Share("ringPlan") LocalRef<Plan> verification) {
		RandomSource fork = original.call(rng);
		Plan plan = verification.get();
		if (plan != null) {
			long seed = fork.getClass() == LegacyRandomSource.class
				? ((StructureRingRngAccess) fork).rustgen$ringSeed().get() : -1;
			plan.check(angle, distance, seed);
		}
		return fork;
	}

	@Inject(method = "generateRingPositions", at = @At("RETURN"))
	private void rustgen$verifyRingEnd(Holder<StructureSet> set, ConcentricRingsStructurePlacement placement,
			CallbackInfoReturnable<CompletableFuture<List<ChunkPos>>> result,
			@Share("ringPlan") LocalRef<Plan> verification, @Share("ringParent") LocalRef<RandomSource> parent) {
		Plan plan = verification.get();
		if (plan != null) plan.finish(((StructureRingRngAccess) parent.get()).rustgen$ringSeed().get());
	}
}
