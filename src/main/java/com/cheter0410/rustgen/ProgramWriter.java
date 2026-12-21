package com.cheter0410.rustgen;

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.material.condition.AbovePreliminarySurfaceCondition;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.HoleCondition;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.NoiseThresholdCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;
import net.minecraft.world.level.levelgen.material.condition.SteepCondition;
import net.minecraft.world.level.levelgen.material.condition.StoneDepthCondition;
import net.minecraft.world.level.levelgen.material.condition.TemperatureCondition;
import net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition;
import net.minecraft.world.level.levelgen.material.condition.WaterCondition;
import net.minecraft.world.level.levelgen.material.condition.YCondition;
import net.minecraft.world.level.levelgen.material.rule.BandlandsRule;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

/** Serialises a {@link MaterialRule} tree into the format parsed by native/src/program.rs. */
final class ProgramWriter {
	// keep in sync with program.rs
	private static final int R_BLOCK = 1, R_BANDLANDS = 2, R_SEQUENCE = 3, R_CONDITION = 4, R_ORE_VEIN = 5;
	// Only programs ending in BAD1 + the material noise-slot count carry four extra stacks.
	// Older libraries reject the suffix as trailing data; retry the identical unextended rule tree.
	private static final int BADLANDS_V1 = 0x42414431;
	private static final int ICEBERG_V1 = 0x49434531;
	private static final boolean STACKS = Boolean.parseBoolean(System.getProperty("rustgen.surfaceNoise", "true"));
	private static final boolean USE_BADLANDS = STACKS && StockFeatureScope.enabled("rustgen.surfaceBadlands");
	private static final boolean USE_ICEBERG = STACKS && StockFeatureScope.enabled("rustgen.surfaceIceberg");
	private static final int C_BIOME = 20, C_NOISE = 21, C_VERTICAL_GRADIENT = 22, C_Y_ABOVE = 23, C_WATER = 24, C_TEMPERATURE = 25,
		C_STEEP = 26, C_NOT = 27, C_HOLE = 28, C_ABOVE_PRELIMINARY = 29, C_STONE_DEPTH = 30;

	static final class Unsupported extends RuntimeException {
		Unsupported(String message) {
			super(message, null, false, false);
		}
	}

	/** A compiled program plus the Java-side tables its slots refer to. */
	record Compiled(MemorySegment handle, List<ResourceKey<NormalNoise>> noises, List<Identifier> randoms, List<DensityFunction> densities,
		boolean[] prefill, RangeSkip[] skips, boolean badlands, boolean iceberg) {
	}

	/**
	 * A density function of the form {@code range_choice(input = <gradient>, ..., when_out_of_range = <constant>)}: for a
	 * volume in which the (cheap) input is out of range everywhere, every value is exactly {@code outOfRange}.
	 */
	record RangeSkip(DensityFunction input, float minInclusive, float maxExclusive, float outOfRange, boolean vertical) {
	}

	private static DensityFunction unwrap(DensityFunction f) {
		while (f instanceof DensityFunctions.HolderHolder(Holder<DensityFunction> holder)) {
			f = holder.value();
		}
		return f;
	}

	static @org.jspecify.annotations.Nullable RangeSkip rangeSkip(DensityFunction function) {
		if (unwrap(function) instanceof RangeChoiceFunction rc
			&& unwrap(rc.whenOutOfRange()) instanceof ConstantFunction(float value)
			&& unwrap(rc.input()) instanceof GradientFunction gradient) {
			return new RangeSkip(rc.input(), rc.minInclusive(), rc.maxExclusive(), value, gradient.axis() == net.minecraft.core.Direction.Axis.Y);
		}
		return null;
	}

	private final WorldGenerationContext context;
	private final IntArrayList code = new IntArrayList();
	private final DoubleArrayList consts = new DoubleArrayList();
	private final List<ResourceKey<NormalNoise>> noises = new ArrayList<>();
	private final List<Identifier> randoms = new ArrayList<>();
	private final List<DensityFunction> densities = new ArrayList<>();
	private final List<Boolean> prefill = new ArrayList<>();

	private ProgramWriter(WorldGenerationContext context) {
		this.context = context;
	}

	static Compiled compile(MaterialRule rule, WorldGenerationContext context) {
		if (SharedConstants.DEBUG_DISABLE_ORE_VEINS || SharedConstants.DEBUG_ORE_VEINS) {
			throw new Unsupported("ore vein debug flags are set");
		}
		ProgramWriter w = new ProgramWriter(context);
		w.rule(rule);
		int baseLength = w.code.size();
		boolean badlands = USE_BADLANDS;
		if (badlands) {
			w.code.add(BADLANDS_V1);
			w.code.add(w.noises.size());
		}
		int beforeIceberg = w.code.size();
		boolean iceberg = USE_ICEBERG;
		if (iceberg) {
			w.code.add(ICEBERG_V1);
			w.code.add(w.noises.size());
		}
		int[] code = w.code.toIntArray();
		double[] consts = w.consts.toDoubleArray();
		MemorySegment handle;
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment codeSeg = arena.allocateFrom(ValueLayout.JAVA_INT, code);
			MemorySegment constSeg = consts.length == 0 ? MemorySegment.NULL : arena.allocateFrom(ValueLayout.JAVA_DOUBLE, consts);
			MemorySegment err = arena.allocate(512);
			handle = (MemorySegment) Native.PROGRAM_NEW.invokeExact(codeSeg, code.length, constSeg, consts.length, err, 512);
			if (handle.address() == 0 && iceberg) {
				iceberg = false;
				Rustgen.warnOnce("native material program lacks ICE1 support; using Java iceberg callbacks");
				handle = (MemorySegment) Native.PROGRAM_NEW.invokeExact(codeSeg, beforeIceberg, constSeg, consts.length, err, 512);
			}
			if (handle.address() == 0 && badlands) {
				badlands = false;
				Rustgen.warnOnce("native material program lacks BAD1 support; using Java badlands callbacks");
				handle = (MemorySegment) Native.PROGRAM_NEW.invokeExact(codeSeg, baseLength, constSeg, consts.length, err, 512);
			}
			if (handle.address() == 0) {
				throw new Unsupported("native rejected program: " + err.getString(0));
			}
		} catch (Unsupported e) {
			throw e;
		} catch (Throwable t) {
			throw new Unsupported("native call failed: " + t);
		}
		boolean[] pf = new boolean[w.prefill.size()];
		RangeSkip[] skips = new RangeSkip[pf.length];
		for (int i = 0; i < pf.length; i++) {
			pf[i] = w.prefill.get(i);
			skips[i] = pf[i] ? rangeSkip(w.densities.get(i)) : null;
		}
		return new Compiled(handle, List.copyOf(w.noises), List.copyOf(w.randoms), List.copyOf(w.densities), pf, skips, badlands, iceberg);
	}

	private static int stateId(BlockState state) {
		return Block.BLOCK_STATE_REGISTRY.getId(state);
	}

	private int noiseSlot(ResourceKey<NormalNoise> key) {
		int i = this.noises.indexOf(key);
		if (i < 0) {
			this.noises.add(key);
			i = this.noises.size() - 1;
		}
		return i;
	}

	private int randomSlot(Identifier name) {
		int i = this.randoms.indexOf(name);
		if (i < 0) {
			this.randoms.add(name);
			i = this.randoms.size() - 1;
		}
		return i;
	}

	private int densitySlot(DensityFunction function, boolean prefilled) {
		for (int i = 0; i < this.densities.size(); i++) {
			if (this.densities.get(i) == function && this.prefill.get(i) == prefilled) {
				return i;
			}
		}
		this.densities.add(function);
		this.prefill.add(prefilled);
		return this.densities.size() - 1;
	}

	private int konst(double v) {
		this.consts.add(v);
		return this.consts.size() - 1;
	}

	private void rule(MaterialRule rule) {
		switch (rule) {
			case MaterialRule.HolderHolder(Holder<MaterialRule> holder) -> this.rule(holder.value());
			case BlockRule(BlockState state) -> {
				this.code.add(R_BLOCK);
				this.code.add(stateId(state));
			}
			case BandlandsRule b -> this.code.add(R_BANDLANDS);
			case SequenceRule(List<MaterialRule> sequence) -> {
				this.code.add(R_SEQUENCE);
				this.code.add(sequence.size());
				for (MaterialRule r : sequence) {
					this.rule(r);
				}
			}
			case ConditionRule(MaterialCondition ifTrue, MaterialRule thenRun) -> {
				this.code.add(R_CONDITION);
				this.condition(ifTrue);
				this.rule(thenRun);
			}
			case OreVeinRule ore -> {
				this.code.add(R_ORE_VEIN);
				this.code.add(stateId(ore.oreBlock()));
				this.code.add(stateId(ore.rawOreBlock()));
				this.code.add(stateId(ore.fillerBlock()));
				this.code.add(Float.floatToRawIntBits(ore.rawOreChance()));
				this.code.add(this.densitySlot(ore.density(), true));
				this.code.add(this.densitySlot(ore.richness(), true));
				this.code.add(this.densitySlot(ore.fillerGap(), false));
				this.code.add(this.randomSlot(Identifier.withDefaultNamespace("ore")));
			}
			default -> throw new Unsupported("unsupported material rule " + rule.getClass().getName());
		}
	}

	private void condition(MaterialCondition condition) {
		switch (condition) {
			case MaterialCondition.HolderHolder(Holder<MaterialCondition> holder) -> this.condition(holder.value());
			case BiomeCondition b -> {
				List<Integer> ids = new ArrayList<>();
				for (Holder<Biome> biome : b.biomes()) {
					ids.add(BiomeIds.id(biome));
				}
				this.code.add(C_BIOME);
				this.code.add(ids.size());
				ids.forEach(this.code::add);
			}
			case NoiseThresholdCondition n -> {
				this.code.add(C_NOISE);
				this.code.add(this.noiseSlot(n.noise()));
				this.code.add(n.is3d() ? 1 : 0);
				this.code.add(this.konst(n.minThreshold()));
				this.code.add(this.konst(n.maxThreshold()));
			}
			case VerticalGradientCondition v -> {
				this.code.add(C_VERTICAL_GRADIENT);
				this.code.add(this.randomSlot(v.randomName()));
				this.code.add(v.trueAtAndBelow().resolveY(this.context));
				this.code.add(v.falseAtAndAbove().resolveY(this.context));
			}
			case YCondition y -> {
				this.code.add(C_Y_ABOVE);
				this.code.add(y.anchor().resolveY(this.context));
				this.code.add(y.surfaceDepthMultiplier());
				this.code.add(y.addStoneDepth() ? 1 : 0);
			}
			case WaterCondition w -> {
				this.code.add(C_WATER);
				this.code.add(w.offset());
				this.code.add(w.surfaceDepthMultiplier());
				this.code.add(w.addStoneDepth() ? 1 : 0);
			}
			case TemperatureCondition t -> this.code.add(C_TEMPERATURE);
			case SteepCondition s -> this.code.add(C_STEEP);
			case NotCondition(MaterialCondition target) -> {
				this.code.add(C_NOT);
				this.condition(target);
			}
			case HoleCondition h -> this.code.add(C_HOLE);
			case AbovePreliminarySurfaceCondition a -> this.code.add(C_ABOVE_PRELIMINARY);
			case StoneDepthCondition s -> {
				this.code.add(C_STONE_DEPTH);
				this.code.add(s.offset());
				this.code.add(s.addSurfaceDepth() ? 1 : 0);
				this.code.add(s.secondaryDepthRange());
				this.code.add(s.surfaceType() == CaveSurface.CEILING ? 1 : 0);
			}
			default -> throw new Unsupported("unsupported material condition " + condition.getClass().getName());
		}
	}
}
