package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.cheter0410.rustgen.NativeStructureJigsawAttach;
import com.cheter0410.rustgen.NativeStructureJigsawAttach.CandidatePlan;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.JigsawBlockInfo;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.world.level.levelgen.structure.pools.JigsawPlacement$Placer")
abstract class JigsawChildAttachmentMixin {
	@WrapOperation(method = "tryPlacingChildren", at = @At(value = "INVOKE", ordinal = 1,
		target = "Lnet/minecraft/world/level/levelgen/structure/pools/StructurePoolElement;getShuffledJigsawBlocks"
			+ "(Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;Lnet/minecraft/core/BlockPos;"
			+ "Lnet/minecraft/world/level/block/Rotation;Lnet/minecraft/util/RandomSource;)Ljava/util/List;"))
	private List<JigsawBlockInfo> rustgen$startChildBatch(StructurePoolElement element, StructureTemplateManager manager,
			BlockPos origin, Rotation rotation, RandomSource random, Operation<List<JigsawBlockInfo>> original,
			@Local(ordinal = 0) JigsawBlockInfo parent, @Share("childMatches") LocalRef<CandidatePlan> matches) {
		var previous = matches.get();
		if (previous != null) previous.finish();
		matches.set(null);
		try (var scope = NativeStructureJigsawAttach.begin(element,parent)) {
			var children = original.call(element,manager,origin,rotation,random);
			if (scope != null) matches.set(scope.take(children));
			return children;
		}
	}

	@WrapOperation(method = "tryPlacingChildren", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/block/JigsawBlock;canAttach"
			+ "(Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate$JigsawBlockInfo;"
			+ "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate$JigsawBlockInfo;)Z"))
	private boolean rustgen$childAtOriginalCandidate(JigsawBlockInfo parent, JigsawBlockInfo child,
			Operation<Boolean> original, @Share("childMatches") LocalRef<CandidatePlan> matches) {
		var plan = matches.get();
		int decision = plan == null ? -1 : plan.next(parent,child);
		if (decision < 0) return original.call(parent,child);
		if (NativeStructureJigsawAttach.verifying()) {
			boolean java = original.call(parent,child);
			NativeStructureJigsawAttach.compare(decision,java);
			return java;
		}
		return decision == 1;
	}

	@Inject(method = "tryPlacingChildren", at = @At("RETURN"))
	private void rustgen$finishLastChildBatch(CallbackInfo callback, @Share("childMatches") LocalRef<CandidatePlan> matches) {
		var previous = matches.get();
		if (previous != null) previous.finish();
	}
}
