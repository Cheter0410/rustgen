package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeStructurePoolShuffle;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.List;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(StructureTemplatePool.class)
abstract class StructureTemplatePoolShuffleMixin {
	@WrapOperation(method = "getShuffledTemplates", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/util/Util;shuffledCopy"
			+ "(Lit/unimi/dsi/fastutil/objects/ObjectArrayList;Lnet/minecraft/util/RandomSource;)Ljava/util/List;"))
	private List<StructurePoolElement> rustgen$shuffleStockPoolCopy(ObjectArrayList<StructurePoolElement> templates,
			RandomSource random, Operation<List<StructurePoolElement>> original) {
		if (!NativeStructurePoolShuffle.eligible(this,templates,random)) return original.call(templates,random);
		if (NativeStructurePoolShuffle.verifying()) {
			return NativeStructurePoolShuffle.verify(templates,random,tape -> original.call(templates,tape));
		}
		return NativeStructurePoolShuffle.shuffle(templates,random);
	}
}
