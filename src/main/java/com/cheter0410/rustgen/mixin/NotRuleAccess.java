package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.levelgen.structure.templatesystem.NotRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(NotRuleTest.class)
public interface NotRuleAccess {
	@Accessor("rule")
	RuleTest wg$rule();
}
