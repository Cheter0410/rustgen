package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(StructureStart.class)
public interface StructureStartReferenceAccess {
	@Accessor("cachedBoundingBox")
	@Nullable BoundingBox rustgen$cachedReferenceBox();
}
