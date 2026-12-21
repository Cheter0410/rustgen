package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeStructurePlacement;
import java.util.Optional;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RandomSpreadStructurePlacement.class)
abstract class RandomSpreadStructurePlacementMixin extends AbstractSpreadingStructurePlacement {
	protected RandomSpreadStructurePlacementMixin(Vec3i offset, FrequencyReductionMethod reduction, float frequency, int salt, Optional<ExclusionZone> exclusion) {
		super(offset, reduction, frequency, salt, exclusion);
	}

	@Shadow public abstract int spacing();
	@Shadow public abstract int separation();
	@Shadow public abstract RandomSpreadType spreadType();

	@Inject(method = "getPotentialStructureChunk", at = @At("HEAD"), cancellable = true)
	private void rustgen$spread(long seed, int x, int z, CallbackInfoReturnable<ChunkPos> ci) {
		if (!NativeStructurePlacement.direct() || ((Object) this).getClass() != RandomSpreadStructurePlacement.class) return;
		ChunkPos result = NativeStructurePlacement.candidate(seed, x, z, spacing(), separation(), salt(), spreadType());
		if (result != null) ci.setReturnValue(result);
	}

	@Inject(method = "getPotentialStructureChunk", at = @At("RETURN"))
	private void rustgen$verifySpread(long seed, int x, int z, CallbackInfoReturnable<ChunkPos> ci) {
		if (!NativeStructurePlacement.verify() || ((Object) this).getClass() != RandomSpreadStructurePlacement.class) return;
		NativeStructurePlacement.check(ci.getReturnValue(), seed, x, z, spacing(), separation(), salt(), spreadType());
	}
}
