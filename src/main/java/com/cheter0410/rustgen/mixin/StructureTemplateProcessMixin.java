package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.cheter0410.rustgen.NativeStructureTemplateFilter;
import com.cheter0410.rustgen.NativeStructureTemplateFilter.Plan;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(StructureTemplate.class)
abstract class StructureTemplateProcessMixin {
	@WrapOperation(method = "processBlockInfos", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructurePlaceSettings;getBoundingBox()Lnet/minecraft/world/level/levelgen/structure/BoundingBox;"))
	private static BoundingBox rustgen$prepareProcessorPositions(StructurePlaceSettings settings, Operation<BoundingBox> original,
			@Local(argsOnly = true, ordinal = 0) BlockPos origin,
			@Local(argsOnly = true, ordinal = 1) BlockPos processorAnchor,
			@Local(argsOnly = true) List<StructureBlockInfo> input,
			@Share("templateProcess") LocalRef<Plan> batch) {
		// Comes after vanilla calls evaluatesEntirePieceState; don't move
		// that callback or the original clip/settings read.
		BoundingBox clip = original.call(settings);
		if (NativeStructureTemplateFilter.processDirect() || NativeStructureTemplateFilter.processVerify()) {
			batch.set(NativeStructureTemplateFilter.processPlan(input, origin, processorAnchor, settings, clip));
		}
		return clip;
	}

	@WrapOperation(method = "processBlockInfos", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate;calculateRelativePosition(Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructurePlaceSettings;Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/BlockPos;"))
	private static BlockPos rustgen$processorPosition(StructurePlaceSettings settings, BlockPos pos, Operation<BlockPos> original,
			@Share("templateProcess") LocalRef<Plan> batch) {
		Plan plan = batch.get();
		if (plan != null && NativeStructureTemplateFilter.processDirect()) {
			var result = plan.next(settings, pos);
			if (result != null) return result;
		}
		BlockPos result = original.call(settings, pos);
		if (plan != null && NativeStructureTemplateFilter.processVerify()) plan.check(settings, pos, result);
		return result;
	}
}
