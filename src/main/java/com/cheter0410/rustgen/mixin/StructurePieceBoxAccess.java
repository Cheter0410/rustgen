package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(BoundingBox.class)
public interface StructurePieceBoxAccess {
	@Accessor("minX") int rustgen$pieceMinX();
	@Accessor("minY") int rustgen$pieceMinY();
	@Accessor("minZ") int rustgen$pieceMinZ();
	@Accessor("maxX") int rustgen$pieceMaxX();
	@Accessor("maxY") int rustgen$pieceMaxY();
	@Accessor("maxZ") int rustgen$pieceMaxZ();
}
