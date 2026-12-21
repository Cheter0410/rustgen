package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeEnvironmentScan;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EnvironmentScanPlacement.class)
abstract class EnvironmentScanMixin {
    @Inject(method = "modify", at = @At("HEAD"), cancellable = true)
    private void rustgen$scan(PlacementContext context, RandomSource random, BlockPos origin,
                               Consumer<BlockPos> consumer, CallbackInfo result) {
        if (NativeEnvironmentScan.tryScan((EnvironmentScanPlacement) (Object) this, context, origin, consumer)) result.cancel();
    }
}
