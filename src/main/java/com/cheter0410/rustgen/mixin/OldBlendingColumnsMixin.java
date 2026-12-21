package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeOldBlendingColumns;
import java.util.Set;
import net.minecraft.core.CompositeDirection.Direction8;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlendingData.class)
abstract class OldBlendingColumnsMixin {
    @Shadow private boolean hasCalculatedData;

    @Shadow private void addValuesForColumn(int index, ChunkAccess chunk, int x, int z) {
        throw new AssertionError();
    }

    @Inject(method = "calculateData", at = @At("HEAD"), cancellable = true, require = 0)
    private void rustgen$oldColumns(ChunkAccess chunk, Set<Direction8> newer, CallbackInfo ci) {
        if (hasCalculatedData) return;
        var plan = NativeOldBlendingColumns.plan(chunk, newer);
        if (plan == null) return;
        // Never replay after a Java world read or cache write. An exception
        // leaves the same earlier columns and the same false latch as vanilla.
        for (int i = 0; i < plan.size(); ++i) addValuesForColumn(plan.slot(i), chunk, plan.x(i), plan.z(i));
        hasCalculatedData = true;
        ci.cancel();
    }
}
