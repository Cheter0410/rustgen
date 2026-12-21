package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.AntiXrayLean;
import com.cheter0410.rustgen.AntiXrayLeanHolder;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.Strategy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** New block sections: keep Anti-Xray's presets beside the palette (see AntiXrayLeanContainerMixin). */
@Mixin(PalettedContainerFactory.class)
public abstract class AntiXrayLeanFactoryMixin {
	@WrapOperation(method = "createForBlockStates", at = @At(value = "NEW",
		target = "(Ljava/lang/Object;Lnet/minecraft/world/level/chunk/Strategy;)Lnet/minecraft/world/level/chunk/PalettedContainer;"))
	private PalettedContainer<BlockState> rustgen$leanNew(Object value, Strategy<BlockState> strategy,
		Operation<PalettedContainer<BlockState>> original) {
		Object[] presets = AntiXrayLean.presetsInScope();
		if (presets == null) {
			return original.call(value, strategy);
		}
		PalettedContainer<BlockState> container = AntiXrayLean.withoutPresets(() -> original.call(value, strategy));
		((AntiXrayLeanHolder) container).rustgen$setAxPresets(presets);
		return container;
	}
}
