package com.cheter0410.rustgen.mixin;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(targets = "net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer")
public interface NoiseBasedAquiferAccess {
	@Accessor("minGridX")
	int wg$minGridX();

	@Accessor("minGridY")
	int wg$minGridY();

	@Accessor("minGridZ")
	int wg$minGridZ();

	@Accessor("gridSizeX")
	int wg$gridSizeX();

	@Accessor("gridSizeZ")
	int wg$gridSizeZ();

	@Accessor("skipSamplingAboveY")
	int wg$skipSamplingAboveY();

	@Accessor("positionalRandomFactory")
	PositionalRandomFactory wg$positionalRandomFactory();

	@Accessor("aquiferLocationCache")
	long[] wg$aquiferLocationCache();

	@Accessor("barrierNoise")
	DensitySampler.Bound wg$barrierNoise();

	@Accessor("globalFluidPicker")
	Aquifer.FluidPicker wg$globalFluidPicker();

	@Accessor("aquiferCache")
	Aquifer.FluidStatus[] wg$aquiferCache();

	@Accessor("exclusion")
	DensitySampler.Bound wg$exclusion();

	@Accessor("fluidLevelFloodednessNoise")
	DensitySampler.Bound wg$fluidLevelFloodednessNoise();

	@Accessor("fluidLevelSpreadNoise")
	DensitySampler.Bound wg$fluidLevelSpreadNoise();

	@Accessor("lavaNoise")
	DensitySampler.Bound wg$lavaNoise();

	@Accessor("surfaceLevel")
	DensitySampler.Bound wg$surfaceLevelSampler();

	@Accessor("surfaceLevelCache")
	Long2IntMap wg$surfaceLevelCache();

	@Invoker("surfaceLevel")
	int wg$surfaceLevel(int x, int z);

	@Invoker("computeFluid")
	Aquifer.FluidStatus wg$computeFluid(int x, int y, int z);

	@Invoker("getAquiferStatus")
	Aquifer.FluidStatus wg$getAquiferStatus(int index);
}
