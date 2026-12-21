package com.cheter0410.rustgen.mixin;

import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LegacyRandomSource.class)
public interface StructureRingRngAccess {
	@Accessor("seed")
	AtomicLong rustgen$ringSeed();
}
