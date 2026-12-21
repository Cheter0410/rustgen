package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeStructurePlacement;
import java.util.Optional;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement.ExclusionZone;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement.FrequencyReductionMethod;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AbstractSpreadingStructurePlacement.class)
abstract class AbstractSpreadingStructurePlacementMixin implements NativeStructurePlacement.ExclusionTarget {
	@Shadow @Final private FrequencyReductionMethod frequencyReductionMethod;
	@Shadow @Final private float frequency;
	@Shadow @Final private int salt;
	@Shadow @Final private Optional<ExclusionZone> exclusionZone;

	@Inject(method = "applyAdditionalChunkRestrictions", at = @At("HEAD"), cancellable = true)
	private void rustgen$reduceFrequency(int x, int z, long seed, CallbackInfoReturnable<Boolean> ci) {
		if (!NativeStructurePlacement.direct() || ((Object) this).getClass() != RandomSpreadStructurePlacement.class) return;
		int result = NativeStructurePlacement.frequency(frequencyReductionMethod, seed, x, z, salt, frequency);
		if (result >= 0) ci.setReturnValue(result != 0);
	}

	@Inject(method = "applyAdditionalChunkRestrictions", at = @At("RETURN"))
	private void rustgen$verifyFrequency(int x, int z, long seed, CallbackInfoReturnable<Boolean> ci) {
		if (!NativeStructurePlacement.verify() || ((Object) this).getClass() != RandomSpreadStructurePlacement.class) return;
		NativeStructurePlacement.checkFrequency(ci.getReturnValueZ(), frequencyReductionMethod, seed, x, z, salt, frequency);
	}

	@Inject(method = "applyInteractionsWithOtherStructures", at = @At("HEAD"), cancellable = true)
	private void rustgen$excludeStructure(ChunkGeneratorStructureState state, int x, int z, CallbackInfoReturnable<Boolean> ci) {
		if (!NativeStructurePlacement.direct() || ((Object) this).getClass() != RandomSpreadStructurePlacement.class
				|| exclusionZone == null || exclusionZone.isEmpty()) return;
		int forbidden = NativeStructurePlacement.exclusion(state, exclusionZone.get(), x, z);
		if (forbidden >= 0) ci.setReturnValue(forbidden == 0);
	}

	@Inject(method = "applyInteractionsWithOtherStructures", at = @At("RETURN"))
	private void rustgen$verifyExclusion(ChunkGeneratorStructureState state, int x, int z, CallbackInfoReturnable<Boolean> ci) {
		if (!NativeStructurePlacement.verify() || ((Object) this).getClass() != RandomSpreadStructurePlacement.class
				|| exclusionZone == null || exclusionZone.isEmpty()) return;
		NativeStructurePlacement.checkExclusion(ci.getReturnValueZ(), state, exclusionZone.get(), x, z);
	}

	@Override
	public int rustgen$exclusionTarget(long seed, int x, int z, int radius) {
		Object target = this;
		if (target.getClass() != RandomSpreadStructurePlacement.class || exclusionZone == null || exclusionZone.isPresent()) return -1;
		RandomSpreadStructurePlacement spread = (RandomSpreadStructurePlacement) target;
		return NativeStructurePlacement.exclusionTarget(seed, x, z, radius, spread.spacing(), spread.separation(),
			salt, spread.spreadType(), frequencyReductionMethod, frequency);
	}
}
