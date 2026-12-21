package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Direction;
import net.minecraft.core.FrontAndTop;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.JigsawBlockEntity.JointType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.pools.LegacySinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.JigsawBlockInfo;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Optional stock child connector matches, combined with the existing real selection-order callback. */
public final class NativeStructureJigsawAttach {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structureJigsawAttach");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureJigsawAttachWitness");
	private static final ThreadLocal<Scope> CHILD = new ThreadLocal<>();
	static final LongAdder BATCHES = new LongAdder();
	static final LongAdder KNOWN = new LongAdder();
	static final LongAdder OBSERVED = new LongAdder();
	static final LongAdder POSITIVE = new LongAdder();
	static final LongAdder NEGATIVE = new LongAdder();
	static final LongAdder VERIFIED = new LongAdder();
	static final LongAdder EARLY_UNVISITED = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureJigsawAttach() {}

	private static final class Binding {
		static final @Nullable MethodHandle PLAN = bind();
		private static @Nullable MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				return lib.find("wg_structure_jigsaw_priority_attach_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
					Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native Jigsaw attachment batch unavailable: " + failure);
				return null;
			}
		}
	}

	private static final class StockStates {
		// No virtual lookup on arbitrary child state. Only frozen vanilla
		// jigsaw orientation objects already known from the stock block.
		static final Map<BlockState,Integer> ORIENTATION = orientations();
		private static Map<BlockState,Integer> orientations() {
			var map = new IdentityHashMap<BlockState,Integer>();
			for (var direction : Direction.values()) {
				if ((direction.ordinal() ^ 1) != direction.getOpposite().ordinal()) return map;
			}
			for (var pair : FrontAndTop.values()) {
				var state = Blocks.JIGSAW.defaultBlockState().setValue(BlockStateProperties.ORIENTATION,pair);
				map.put(state,pair.front().ordinal() | (pair.top().ordinal() << 3));
			}
			return map;
		}
	}

	public static @Nullable Scope begin(StructurePoolElement element, JigsawBlockInfo parent) {
		if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Binding.PLAN == null
				|| parent == null || parent.target() == null || element == null) return null;
		var type = element.getClass();
		if (type != SinglePoolElement.class && type != LegacySinglePoolElement.class) return null;
		var wire = StockStates.ORIENTATION.get(parent.state());
		if (wire == null) return null;
		var scope = new Scope(CHILD.get(), element, parent, parent.target(),
			wire | (parent.jointType() == JointType.ROLLABLE ? 64 : 0));
		CHILD.set(scope);
		return scope;
	}

	static @Nullable Scope current(Object element) {
		var scope = ENABLED ? CHILD.get() : null;
		return scope != null && scope.element == element ? scope : null;
	}

	public static boolean verifying() { return NativeSurface.MODE == NativeSurface.Mode.VERIFY; }

	public static void compare(int expected, boolean vanilla) {
		if (WITNESS) VERIFIED.increment();
		if (vanilla != (expected == 1)) {
			MISMATCHES.increment();
			Rustgen.warnOnce("Jigsaw attachment batch MISMATCH: kept original Java result");
		}
	}

	public static final class Scope implements AutoCloseable {
		private final @Nullable Scope previous;
		private final StructurePoolElement element;
		private final JigsawBlockInfo parent;
		private final Identifier target;
		private final int parentWire;
		private @Nullable List<JigsawBlockInfo> published;
		private @Nullable CandidatePlan batch;

		private Scope(@Nullable Scope previous, StructurePoolElement element, JigsawBlockInfo parent, Identifier target, int wire) {
			this.previous = previous;
			this.element = element;
			this.parent = parent;
			this.target = target;
			this.parentWire = wire;
		}

		boolean plan(JigsawBlockInfo[] source, int[] data) {
			int length = source.length;
			for (int i = 0; i < length; i++) {
				var connector = source[i];
				var wire = StockStates.ORIENTATION.get(connector.state());
				if (wire == null) return false;
				var name = connector.name();
				data[length+i] = wire | (name != null && !target.equals(name) ? 64 : 0);
			}
			try {
				return (int) Binding.PLAN.invokeExact(MemorySegment.ofArray(data),length,parentWire) == length;
			} catch (Throwable failure) {
				Rustgen.warnOnce("native Jigsaw attachment batch failed: " + failure);
				return false;
			}
		}

		void publish(List<JigsawBlockInfo> shuffled, JigsawBlockInfo[] source, int[] data) {
			if (published != null) {
				// A non-stock reentrant shuffle may produce more than one
				// candidate batch in this scope. Only an unambiguous result is usable.
				batch = null;
				return;
			}
			published = shuffled;
			batch = new CandidatePlan(parent, source, data);
		}

		public @Nullable CandidatePlan take(List<JigsawBlockInfo> actual) {
			if (published != actual || batch == null) return null;
			if (WITNESS) {
				BATCHES.increment();
				KNOWN.add(batch.source.length);
			}
			return batch;
		}

		@Override public void close() {
			if (previous == null) CHILD.remove();
			else CHILD.set(previous);
		}
	}

	public static final class CandidatePlan {
		private final JigsawBlockInfo parent;
		private final JigsawBlockInfo[] source;
		private final int[] data;
		private int cursor;
		private boolean sawAccepted;

		private CandidatePlan(JigsawBlockInfo parent, JigsawBlockInfo[] source, int[] data) {
			this.parent = parent;
			this.source = source;
			this.data = data;
		}

		public int next(JigsawBlockInfo actualParent, JigsawBlockInfo actualChild) {
			if (cursor < 0 || cursor >= source.length || parent != actualParent) return -1;
			int entry = data[2 * source.length + cursor];
			if (actualChild != source[entry >>> 1]) {
				cursor = -1;
				return -1;
			}
			cursor++;
			int accepted = entry & 1;
			sawAccepted |= accepted == 1;
			if (WITNESS) {
				OBSERVED.increment();
				(accepted == 1 ? POSITIVE : NEGATIVE).increment();
			}
			return accepted;
		}

		public void finish() {
			if (WITNESS && sawAccepted && cursor > 0 && cursor < source.length) {
				EARLY_UNVISITED.add(source.length - cursor);
			}
		}
	}
}
