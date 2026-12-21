package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.AntiXrayLean;
import com.cheter0410.rustgen.AntiXrayLeanHolder;
import com.cheter0410.rustgen.NativeSurface;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Anti-Xray presets live beside the palette and only enter a temporary copy when a chunk packet is written. */
@Mixin(PalettedContainer.class)
public abstract class AntiXrayLeanContainerMixin<T> implements AntiXrayLeanHolder {
	@Unique
	private Object @Nullable [] rustgen$axPresets;

	@Shadow
	@Final
	private Strategy<T> strategy;

	@Shadow
	public abstract void acquire();

	@Shadow
	public abstract void release();

	@Override
	public Object @Nullable [] rustgen$axPresets() {
		return this.rustgen$axPresets;
	}

	@Override
	public void rustgen$setAxPresets(Object @Nullable [] presets) {
		this.rustgen$axPresets = presets;
	}

	@WrapOperation(method = "unpack", at = @At(value = "NEW",
		target = "(Lnet/minecraft/world/level/chunk/Strategy;Lnet/minecraft/world/level/chunk/Configuration;Lnet/minecraft/util/BitStorage;Lnet/minecraft/world/level/chunk/Palette;)Lnet/minecraft/world/level/chunk/PalettedContainer;"))
	private static <T> PalettedContainer<T> rustgen$leanUnpack(Strategy<T> strategy, Configuration configuration, BitStorage storage,
		Palette<T> palette, Operation<PalettedContainer<T>> original) {
		Object[] presets = AntiXrayLean.presetsInScope();
		if (presets == null) {
			return original.call(strategy, configuration, storage, palette);
		}
		PalettedContainer<T> container = AntiXrayLean.withoutPresets(() -> original.call(strategy, configuration, storage, palette));
		((AntiXrayLeanHolder) container).rustgen$setAxPresets(presets);
		return container;
	}

	@Inject(method = {"copy", "recreate"}, at = @At("RETURN"))
	private void rustgen$keepPresets(CallbackInfoReturnable<PalettedContainer<T>> cir) {
		if (this.rustgen$axPresets != null) {
			((AntiXrayLeanHolder) cir.getReturnValue()).rustgen$setAxPresets(this.rustgen$axPresets);
		}
	}

	@Inject(method = "getSerializedSize", at = @At("HEAD"), cancellable = true)
	private void rustgen$packetSize(CallbackInfoReturnable<Integer> cir) {
		if (this.rustgen$axPresets == null) {
			return;
		}
		try {
			Object data = NativeSurface.CONTAINER_DATA.getVolatile((PalettedContainer<?>) (Object) this);
			Object expanded = AntiXrayLean.packetData((PalettedContainer<?>) (Object) this, data, this.rustgen$axPresets, this.strategy);
			if (expanded != null) {
				cir.setReturnValue(AntiXrayLean.serializedSize(expanded, this.strategy));
			}
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	@Inject(method = "write", at = @At("HEAD"), cancellable = true)
	private void rustgen$packetWrite(FriendlyByteBuf buf, CallbackInfo ci) {
		if (this.rustgen$axPresets == null) {
			return;
		}
		this.acquire();
		try {
			Object data = NativeSurface.CONTAINER_DATA.getVolatile((PalettedContainer<?>) (Object) this);
			if (AntiXrayLean.write((PalettedContainer<?>) (Object) this, data, this.rustgen$axPresets, this.strategy, buf)) {
				ci.cancel();
			}
		} catch (Throwable t) {
			throw new RuntimeException(t);
		} finally {
			this.release();
		}
	}
}
