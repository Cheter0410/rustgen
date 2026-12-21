package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeStructureJigsawOrder;
import java.util.List;
import net.minecraft.world.level.levelgen.structure.pools.LegacySinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.JigsawBlockInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SinglePoolElement.class)
abstract class JigsawSelectionOrderMixin {
	@WrapOperation(method = "getShuffledJigsawBlocks", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/pools/SinglePoolElement;sortBySelectionPriority(Ljava/util/List;)V"))
	private void rustgen$stableAfterOriginalShuffle(List<JigsawBlockInfo> shuffled, Operation<Void> original) {
		Class<?> type = ((Object) this).getClass();
		if (type != SinglePoolElement.class && type != LegacySinglePoolElement.class) {
			original.call(shuffled);
			return;
		}
		var order = NativeStructureJigsawOrder.plan(this,shuffled);
		if (order == null) {
			original.call(shuffled);
		} else if (!NativeStructureJigsawOrder.useNativeOrder()) {
			original.call(shuffled);
			if (order.check(shuffled)) order.publish(shuffled);
		} else {
			// Exact ArrayList: replaceAll mutates this same list and increments
			// its modCount once, like the stock sort; no template/RNG/placer work.
			shuffled.replaceAll(order);
			order.publish(shuffled);
		}
	}
}
