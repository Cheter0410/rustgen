package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockStateMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.HeightMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Optional 26.3 ore selection, with Java still owning live world access and its RNG. */
final class NativeOreDecisions {
	static final int LIMIT = 32;
	static final int WRITE = 32, DRAW = 64, AIR = 96, SLOT_MASK = LIMIT - 1;
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.oreSelection");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.oreSelectionWitness");
	static final boolean SINGLE_WRITE_HEAD = Boolean.getBoolean("rustgen.oreSingleWriteHead");
	static final LongAdder STEPS = new LongAdder(), VERIFIED = new LongAdder(), MISMATCHES = new LongAdder(),
		DRAWS = new LongAdder(), AIR_CHECKS = new LongAdder(), WRITES = new LongAdder(),
		DIRECT_WRITES = new LongAdder();

	private NativeOreDecisions() { }

	static boolean available() {
		return ENABLED && bound();
	}

	static boolean bound() {
		return NativeSurface.MODE != NativeSurface.Mode.OFF && Binding.STEP != null;
	}

	private static final class Binding {
		static final MethodHandle STEP = bind();

		private static MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				return lib == null ? null : lib.find("wg_ore_replacement_v1")
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
						FunctionDescriptor.of(JAVA_INT, JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT, JAVA_FLOAT, JAVA_INT, JAVA_FLOAT),
						Linker.Option.critical(true)))
					.orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native ore replacement ABI unavailable: " + failure);
				return null;
			}
		}
	}

	private static final class Fields {
		static final VarHandle MIN = field(HeightMatchTest.class, "minInclusive", int.class);
		static final VarHandle MAX = field(HeightMatchTest.class, "maxInclusive", int.class);
		static final VarHandle BLOCK = field(BlockMatchTest.class, "block", Block.class);
		static final VarHandle STATE = field(BlockStateMatchTest.class, "blockState", BlockState.class);

		private static VarHandle field(Class<?> owner, String name, Class<?> type) {
			try {
				return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type);
			} catch (ReflectiveOperationException | RuntimeException failure) {
				Rustgen.warnOnce("native ore rule unsupported: " + owner.getSimpleName() + "." + name);
				return null;
			}
		}
	}

	static boolean bounds(RuleTest exactHeight, int[] out, int slot) {
		if (exactHeight.getClass() != HeightMatchTest.class || Fields.MIN == null || Fields.MAX == null) return false;
		out[slot * 2] = (int) Fields.MIN.get((HeightMatchTest) exactHeight);
		out[slot * 2 + 1] = (int) Fields.MAX.get((HeightMatchTest) exactHeight);
		return true;
	}

	static Block block(RuleTest test) {
		return test.getClass() == BlockMatchTest.class && Fields.BLOCK != null
			? (Block) Fields.BLOCK.get((BlockMatchTest) test) : null;
	}

	static BlockState state(RuleTest test) {
		return test.getClass() == BlockStateMatchTest.class && Fields.STATE != null
			? (BlockState) Fields.STATE.get((BlockStateMatchTest) test) : null;
	}

	static final class Program {
		private static final byte UNCONFIRMED = 0, CONFIRMED_SINGLE_WRITE = 1, NOT_APPLICABLE = 2, UNHEALTHY = -1;
		final int[] bounds = new int[LIMIT * 2];
		private final MemorySegment boundsMemory = MemorySegment.ofArray(bounds);
		private byte bindingState;

		Program() {
			this(false);
		}

		Program(boolean oreFastOwner) {
			bindingState = oreFastOwner && SINGLE_WRITE_HEAD && NativeSurface.MODE == NativeSurface.Mode.NATIVE
				? UNCONFIRMED : NOT_APPLICABLE;
		}

		private static boolean singleWriteHead(long flags, int n, float discard) {
			return n == 1 && flags == 1L && Float.floatToRawIntBits(discard) == 0;
		}

		/** Call only before the first step. Flags were observed in their original order. */
		boolean tryKnownSingleWriteHead(long flags, int n, float discard) {
			if (bindingState != CONFIRMED_SINGLE_WRITE || !singleWriteHead(flags, n, discard)) return false;
			if (WITNESS) DIRECT_WRITES.increment();
			return true;
		}

		int step(long flags, int n, int y, float discard, int pending, float reply) {
			int decision = -1;
			if (bindingState != UNHEALTHY) {
				try {
					decision = (int) Binding.STEP.invokeExact(flags, boundsMemory, n, y, discard, pending, reply);
				} catch (Throwable failure) {
					Rustgen.warnOnce("native ore replacement call failed: " + failure);
				}
			}
			if (decision != 0 && (decision < WRITE || decision >= AIR + LIMIT || (decision & SLOT_MASK) >= n)) {
				// A boundary request may already have been answered. Resume the
				// Java continuation with that answer rather than restarting the draw.
				bindingState = UNHEALTHY;
				return javaStep(flags, n, y, discard, pending, reply);
			}
			// Only a real, accepted result may establish the shortcut. A missing
			// binding, a Java continuation or any Verify step never establishes it.
			if (bindingState == UNCONFIRMED && decision == WRITE && pending == 0 && singleWriteHead(flags, n, discard)) {
				bindingState = CONFIRMED_SINGLE_WRITE;
			}
			if (WITNESS) {
				STEPS.increment();
				switch (decision & ~SLOT_MASK) {
					case WRITE -> WRITES.increment();
					case DRAW -> DRAWS.increment();
					case AIR -> AIR_CHECKS.increment();
				}
			}
			if (NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
				int reference = javaStep(flags, n, y, discard, pending, reply);
				VERIFIED.increment();
				if (decision != reference) {
					MISMATCHES.increment();
					Rustgen.warnOnce("ore replacement decision MISMATCH: Java continuation retained");
				}
				return reference;
			}
			return decision;
		}

		private int javaStep(long flags, int n, int y, float discard, int pending, float reply) {
			int first = 0;
			if (pending != 0) {
				int slot = pending & SLOT_MASK;
				if ((pending & ~SLOT_MASK) == DRAW) return (reply >= discard ? WRITE : AIR) + slot;
				if (reply == 0.0F) return WRITE + slot;
				first = slot + 1;
			}
			for (int slot = first; slot < n; slot++) {
				long flag = (flags >>> (2 * slot)) & 3L;
				if (flag == 1L || (flag == 2L && bounds[2 * slot] <= y && y <= bounds[2 * slot + 1])) {
					return (discard == 0.0F ? WRITE : discard == 1.0F ? AIR : DRAW) + slot;
				}
			}
			return 0;
		}
	}
}
