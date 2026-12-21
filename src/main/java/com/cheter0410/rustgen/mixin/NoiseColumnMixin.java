package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeNoiseColumn;
import java.util.OptionalInt;
import java.util.function.Predicate;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class NoiseColumnMixin {
    @Inject(method = "iterateNoiseColumn", at = @At("HEAD"), cancellable = true)
    private void rustgen$noiseColumn(LevelHeightAccessor height, RandomState state, int x, int z,
                                     MutableObject<NoiseColumn> output, Predicate<BlockState> opaque,
                                     CallbackInfoReturnable<OptionalInt> callback) {
        var replacement = NativeNoiseColumn.run((NoiseBasedChunkGenerator) (Object) this,
            height, state, x, z, output, opaque);
        if (replacement != null) callback.setReturnValue(replacement);
    }
}
