package com.cheter0410.rustgen.mixin;

import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(TagMatchTest.class)
public interface TagMatchTestAccess {
	@Accessor("tag")
	TagKey<Block> wg$tag();
}
