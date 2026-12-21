package com.cheter0410.rustgen.mixin;

import java.util.List;
import net.minecraft.world.level.levelgen.structure.templatesystem.AllOfRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.AnyOfRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin({AllOfRuleTest.class, AnyOfRuleTest.class})
public interface CompositeRuleAccess {
	@Accessor("rules")
	List<RuleTest> wg$rules();
}
