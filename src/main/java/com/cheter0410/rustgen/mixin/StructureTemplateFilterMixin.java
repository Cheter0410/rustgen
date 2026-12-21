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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.Palette;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(StructureTemplate.class)
abstract class StructureTemplateFilterMixin {
	private static final String TARGET = "filterBlocks(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructurePlaceSettings;Lnet/minecraft/world/level/block/Block;Z)Lit/unimi/dsi/fastutil/objects/ObjectArrayList;";

	@WrapOperation(method = TARGET, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate$Palette;blocks(Lnet/minecraft/world/level/block/Block;)Ljava/util/List;"))
	private List<StructureBlockInfo> rustgen$prepareFilter(Palette palette, Block block, Operation<List<StructureBlockInfo>> original,
			@Local(argsOnly = true) BlockPos origin, @Local(argsOnly = true) StructurePlaceSettings settings,
			@Local(argsOnly = true) boolean transform, @Local BoundingBox clip,
			@Share("templateFilter") LocalRef<Plan> batch) {
		List<StructureBlockInfo> selected = original.call(palette, block);
		if (transform && ((Object) this).getClass() == StructureTemplate.class
				&& (NativeStructureTemplateFilter.direct() || NativeStructureTemplateFilter.verify())) {
			batch.set(NativeStructureTemplateFilter.plan(selected, origin, settings, clip));
		}
		return selected;
	}

	@WrapOperation(method = TARGET, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate;calculateRelativePosition(Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructurePlaceSettings;Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/BlockPos;"))
	private BlockPos rustgen$filterPosition(StructurePlaceSettings settings, BlockPos source, Operation<BlockPos> original,
			@Share("templateFilter") LocalRef<Plan> batch) {
		Plan plan = batch.get();
		if (plan != null && NativeStructureTemplateFilter.direct()) {
			BlockPos pos = plan.next(settings, source);
			if (pos != null) return pos;
		}
		BlockPos result = original.call(settings, source);
		if (plan != null && NativeStructureTemplateFilter.verify()) plan.check(settings, source, result);
		return result;
	}
}
