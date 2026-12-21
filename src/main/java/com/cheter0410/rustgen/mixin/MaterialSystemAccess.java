package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(MaterialSystem.class)
public interface MaterialSystemAccess {
	@Accessor("defaultBlock")
	BlockState wg$defaultBlock();

	@Accessor("clayBands")
	BlockState[] wg$clayBands();

	@Accessor("clayBandsOffsetNoise")
	Noise wg$clayBandsOffsetNoise();

	@Accessor("badlandsPillarNoise")
	Noise wg$badlandsPillarNoise();

	@Accessor("badlandsPillarRoofNoise")
	Noise wg$badlandsPillarRoofNoise();

	@Accessor("badlandsSurfaceNoise")
	Noise wg$badlandsSurfaceNoise();

	@Accessor("icebergPillarNoise")
	Noise wg$icebergPillarNoise();

	@Accessor("icebergPillarRoofNoise")
	Noise wg$icebergPillarRoofNoise();

	@Accessor("icebergSurfaceNoise")
	Noise wg$icebergSurfaceNoise();

	@Accessor("noiseRandom")
	PositionalRandomFactory wg$noiseRandom();

	@Accessor("surfaceNoise")
	Noise wg$surfaceNoise();

	@Accessor("surfaceSecondaryNoise")
	Noise wg$surfaceSecondaryNoise();

	@Invoker("getSurfaceDepth")
	int wg$getSurfaceDepth(int blockX, int blockZ);

	@Invoker("getSurfaceSecondary")
	double wg$getSurfaceSecondary(int blockX, int blockZ);
}
