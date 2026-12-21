package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.ClimateIndex;
import net.minecraft.world.level.biome.Climate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Climate.ParameterList.class)
abstract class ClimateParameterListMixin {
	@Unique private volatile ClimateIndex wg$index;

	@Unique
	private synchronized ClimateIndex wg$createIndex() {
		if (this.wg$index == null) this.wg$index = ClimateIndex.create((Climate.ParameterList<?>) (Object) this);
		return this.wg$index;
	}

	@Inject(method = "findValueIndex(Lnet/minecraft/world/level/biome/Climate$TargetPoint;)Ljava/lang/Object;", at = @At("HEAD"), cancellable = true)
	private void wg$lookup(Climate.TargetPoint target, CallbackInfoReturnable<Object> cir) {
		if (!ClimateIndex.ENABLED) return;
		ClimateIndex index = this.wg$index;
		if (index == null) index = this.wg$createIndex();
		if (index == ClimateIndex.UNSUPPORTED) return;
		Object result = index.lookup(target);
		if (result != null && !ClimateIndex.VERIFY) cir.setReturnValue(result);
	}

	@Inject(method = "findValueIndex(Lnet/minecraft/world/level/biome/Climate$TargetPoint;)Ljava/lang/Object;", at = @At("RETURN"))
	private void wg$verify(Climate.TargetPoint target, CallbackInfoReturnable<Object> cir) {
		if (ClimateIndex.VERIFY && this.wg$index != null && this.wg$index != ClimateIndex.UNSUPPORTED) {
			this.wg$index.verify(cir.getReturnValue());
		}
	}
}
