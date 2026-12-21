package com.cheter0410.rustgen;

import org.jspecify.annotations.Nullable;

/** Implemented by PalettedContainer (see AntiXrayLeanContainerMixin): the Anti-Xray presets kept outside the palette. */
public interface AntiXrayLeanHolder {
	Object @Nullable [] rustgen$axPresets();

	void rustgen$setAxPresets(Object @Nullable [] presets);
}
