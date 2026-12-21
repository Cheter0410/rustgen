package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.DiskFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Keep the original mutable cursor, providers and world operations under Rust disk traversal. */
public final class NativeDisk {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.diskFeature");
	private static final boolean REUSE = Boolean.getBoolean("rustgen.diskReuseCallback");
	private static final boolean FIRST_CELL = Boolean.getBoolean("rustgen.diskFirstCell");
	private static final boolean TARGET_PROVIDER_BATCH = Boolean.getBoolean("rustgen.diskTargetProvider");
	private static final boolean WRITE_MARK_BATCH = Boolean.getBoolean("rustgen.diskWriteMark");
	private static final boolean COLUMN_WITNESS = Boolean.getBoolean("rustgen.diskColumnWitness");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.diskCallbackWitness");
	private static final ThreadLocal<Call> FRAME = ThreadLocal.withInitial(Call::new);
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int RADIUS = 0, COLUMN = 1, TARGET = 2, PROVIDE = 3, WRITE = 4, MARK_ABOVE = 5, FIRST_TARGET = 6,
		FIRST_TARGET_PROVIDER = 7, TARGET_PROVIDER = 8, WRITE_MARK = 9;
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), EMPTY = new LongAdder(), ABORTED = new LongAdder();
	private static final LongAdder SETUPS = new LongAdder(), REUSED = new LongAdder(), NESTED = new LongAdder();

	private static final class ColumnReceipt {
		static final LongAdder SEPARATE = new LongAdder(), COMBINED = new LongAdder(), TOTAL = new LongAdder();
		static final LongAdder PROVIDERS = new LongAdder(), FUSED_PROVIDERS = new LongAdder();
		static final LongAdder SEPARATE_MARKS = new LongAdder(), FUSED_MARKS = new LongAdder(), FUSED_WRITES = new LongAdder();
		static {
			Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.printf(
				"WG_DISK_COLUMNS separate=%d combined=%d upcalls=%d complete=%d empty=%d aborted=%d providers=%d fused_providers=%d separate_marks=%d fused_marks=%d fused_writes=%d%n",
				SEPARATE.sum(), COMBINED.sum(), TOTAL.sum(), COMPLETE.sum(), EMPTY.sum(), ABORTED.sum(),
				PROVIDERS.sum(), FUSED_PROVIDERS.sum(), SEPARATE_MARKS.sum(), FUSED_MARKS.sum(), FUSED_WRITES.sum()), "wg-disk-columns"));
		}
	}

	private NativeDisk() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle callback, MemorySegment shared) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_disk_feature_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var signature = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS);
				var entry = FIRST_CELL ? library.find("wg_disk_feature_v2").orElse(symbol.get()) : symbol.get();
				if (FIRST_CELL && TARGET_PROVIDER_BATCH) {
					entry = library.find("wg_disk_feature_v3").orElse(entry);
					if (WRITE_MARK_BATCH) entry = library.find("wg_disk_feature_v4").orElse(entry);
				}
				var place = linker.downcallHandle(entry, signature);
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(int.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, callback, sharedStub(linker));
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native disk feature unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	private static MemorySegment sharedStub(Linker linker) {
		if (!REUSE) return MemorySegment.NULL;
		try {
			var target = MethodHandles.lookup().findStatic(NativeDisk.class, "sharedDispatch",
				MethodType.methodType(int.class, int.class, int.class, int.class, int.class));
			var stub = linker.upcallStub(target, CALLBACK, Arena.global());
			if (WITNESS) SETUPS.increment();
			return stub;
		} catch (Exception | LinkageError unavailable) {
			Rustgen.warnOnce("shared native disk callback unavailable, retaining the scoped callback: " + unavailable);
			return MemorySegment.NULL;
		}
	}

	private static int sharedDispatch(int op, int x, int y, int z) {
		var frame = FRAME.get();
		return frame.feature == null ? Integer.MIN_VALUE : frame.dispatch(op, x, y, z);
	}

	/** -1 chooses vanilla before any RNG or world access; other values are its completed outcomes. */
	public static int tryPlace(DiskFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class ||
			level.getClass() != WorldGenRegion.class) return -1;
		var radius = feature.radius();
		if (!(radius instanceof ConstantInt || radius instanceof UniformInt) ||
			radius.minInclusive() < 0 || radius.maxInclusive() > 8 || radius.minInclusive() > radius.maxInclusive()) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		try {
			if (hooks.shared.address() != 0) {
				var frame = FRAME.get();
				if (frame.feature == null) {
					frame.begin(feature, level, random);
					try {
						if (WITNESS) REUSED.increment();
						return invoke(hooks, frame, origin, hooks.shared);
					} finally {
						frame.clear();
					}
				}
				// An original target/provider may place a second disk on this
				// thread. Its callback must not touch the outer cursor or state.
				if (WITNESS) NESTED.increment();
			}
			var call = new Call();
			call.begin(feature, level, random);
			try (Arena arena = Arena.ofConfined()) {
				var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
				if (WITNESS) SETUPS.increment();
				return invoke(hooks, call, origin, cb);
			}
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native disk feature failed", failure);
		}
	}

	private static int invoke(Hooks hooks, Call call, BlockPos origin, MemorySegment callback) throws Throwable {
		call.originY = origin.getY();
		int result = (int) hooks.place.invokeExact(origin.getX(), origin.getY(), origin.getZ(), call.feature.halfHeight(), callback);
		if (call.error != null) throw call.error;
		if (result == -1 && call.cursor == null) return -1;
		if (result == 0) EMPTY.increment();
		else if (result == 1) COMPLETE.increment();
		else throw new IllegalStateException("native disk feature returned " + result);
		return result;
	}

	private static final class Call {
		DiskFeature feature;
		WorldGenLevel level;
		RandomSource random;
		BlockPos.MutableBlockPos cursor;
		BlockState pending;
		int originY;
		Throwable error;

		void begin(DiskFeature feature, WorldGenLevel level, RandomSource random) {
			this.level = level;
			this.random = random;
			this.feature = feature;
		}

		void clear() {
			this.feature = null;
			this.level = null;
			this.random = null;
			this.cursor = null;
			this.pending = null;
			this.error = null;
		}

		private int provide() {
			pending = feature.stateProvider().value().getOptionalState(level, random, cursor);
			return pending == null ? 0 : 1;
		}

		private int targetAndProvide(int y) {
			if (!feature.target().test(level, cursor.setY(y))) return 0;
			if (COLUMN_WITNESS) ColumnReceipt.FUSED_PROVIDERS.increment();
			return 1 + provide();
		}

		int dispatch(int op, int x, int y, int z) {
			if (COLUMN_WITNESS) ColumnReceipt.TOTAL.increment();
			try {
				return switch (op) {
					case RADIUS -> {
						int chosen = feature.radius().sample(random);
						cursor = new BlockPos.MutableBlockPos();
						yield chosen;
					}
					case COLUMN -> {
						if (COLUMN_WITNESS) ColumnReceipt.SEPARATE.increment();
						cursor.set(x, y, z);
						yield 1;
					}
					case TARGET -> feature.target().test(level, cursor.setY(y)) ? 1 : 0;
					case FIRST_TARGET -> {
						if (COLUMN_WITNESS) ColumnReceipt.COMBINED.increment();
						cursor.set(x, originY, z);
						yield feature.target().test(level, cursor.setY(y)) ? 1 : 0;
					}
					case FIRST_TARGET_PROVIDER -> {
						if (COLUMN_WITNESS) ColumnReceipt.COMBINED.increment();
						cursor.set(x, originY, z);
						yield targetAndProvide(y);
					}
					case TARGET_PROVIDER -> targetAndProvide(y);
					case PROVIDE -> {
						if (COLUMN_WITNESS) ColumnReceipt.PROVIDERS.increment();
						yield provide();
					}
					case WRITE -> level.setBlock(cursor, pending, Block.UPDATE_CLIENTS) ? 1 : 0;
					case WRITE_MARK -> {
						if (COLUMN_WITNESS) ColumnReceipt.FUSED_WRITES.increment();
						// Vanilla does not test the returned boolean. A thrown write,
						// unlike false, exits before even attempting the mark.
						level.setBlock(cursor, pending, Block.UPDATE_CLIENTS);
						if (COLUMN_WITNESS) ColumnReceipt.FUSED_MARKS.increment();
						feature.markAboveForPostProcessing(level, cursor);
						yield 1;
					}
					case MARK_ABOVE -> {
						if (COLUMN_WITNESS) ColumnReceipt.SEPARATE_MARKS.increment();
						feature.markAboveForPostProcessing(level, cursor);
						yield 1;
					}
					default -> throw new IllegalArgumentException("unknown disk operation " + op);
				};
			} catch (Throwable failure) {
				error = failure;
				return Integer.MIN_VALUE;
			}
		}
	}

	static long completed() { return COMPLETE.sum(); }
	static long empty() { return EMPTY.sum(); }
	static long aborted() { return ABORTED.sum(); }
	static long setups() { return SETUPS.sum(); }
	static long reused() { return REUSED.sum(); }
	static long nested() { return NESTED.sum(); }

	static boolean frameCleared() {
		var frame = FRAME.get();
		return frame.feature == null && frame.level == null && frame.random == null
			&& frame.cursor == null && frame.pending == null && frame.error == null;
	}
}
