package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.UnaryOperator;
import com.cheter0410.rustgen.NativeStructureJigsawAttach.Scope;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.JigsawBlockInfo;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Computes one stable permutation after Java has selected, transformed and shuffled the stock connectors. */
public final class NativeStructureJigsawOrder {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structureJigsawOrder");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureJigsawOrderWitness");
	private static final int MAX_CONNECTORS = 1024;
	static final LongAdder NATIVE_BATCHES = new LongAdder();
	static final LongAdder NATIVE_CONNECTORS = new LongAdder();
	static final LongAdder VERIFIED_ORDERS = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureJigsawOrder() { }

	private static final class Binding {
		static final @Nullable MethodHandle SORT = bind();

		private static @Nullable MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				return lib.find("wg_structure_jigsaw_priority_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
					Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure jigsaw selection order unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean useNativeOrder() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE;
	}

	public static @Nullable Ordering plan(Object element, List<JigsawBlockInfo> shuffled) {
		var attachment = NativeStructureJigsawAttach.current(element);
		if ((!ENABLED && attachment == null) || NativeSurface.MODE == NativeSurface.Mode.OFF
				|| shuffled == null || shuffled.getClass() != ArrayList.class) return null;
		int size = shuffled.size();
		if (size < (attachment != null ? 1 : 2) || size > MAX_CONNECTORS) return null;
		var source = new JigsawBlockInfo[size];
		var data = new int[(attachment == null ? 2 : 3) * size];
		for (int i = 0; i < size; i++) {
			Object item = ((List<?>) shuffled).get(i);
			if (!(item instanceof JigsawBlockInfo connector)) return null;
			source[i] = connector;
			data[i] = connector.selectionPriority();
			data[(attachment == null ? 1 : 2) * size+i] = -1;
		}
		if (attachment == null || !attachment.plan(source,data)) {
			attachment = null;
			if (!ENABLED || Binding.SORT == null || size < 2) return null;
			try {
				if ((int) Binding.SORT.invokeExact(MemorySegment.ofArray(data),size) != size) return null;
			} catch (Throwable failure) {
				Rustgen.warnOnce("native structure jigsaw selection order failed: " + failure);
				return null;
			}
		}
		var used = new boolean[size];
		int shift = attachment == null ? 0 : 1;
		int offset = size << shift;
		for (int i = offset; i < offset + size; i++) {
			int index = data[i] >>> shift;
			if (index >= size || used[index]) return null;
			used[index] = true;
		}
		if (WITNESS) {
			NATIVE_BATCHES.increment();
			NATIVE_CONNECTORS.add(size);
		}
		return new Ordering(source,data,attachment,offset,shift);
	}

	public static final class Ordering implements UnaryOperator<JigsawBlockInfo> {
		private final JigsawBlockInfo[] source;
		private final int[] data;
		private final @Nullable Scope attachment;
		private final int offset;
		private final int shift;
		private int cursor;

		private Ordering(JigsawBlockInfo[] source, int[] data, @Nullable Scope attachment,
				int offset, int shift) {
			this.source = source;
			this.data = data;
			this.attachment = attachment;
			this.offset = offset;
			this.shift = shift;
			this.cursor = offset;
		}

		@Override public JigsawBlockInfo apply(JigsawBlockInfo previous) {
			return source[data[cursor++] >>> shift];
		}

		public void publish(List<JigsawBlockInfo> order) {
			if (attachment != null) attachment.publish(order,source,data);
		}

		public boolean check(List<JigsawBlockInfo> javaOrder) {
			if (WITNESS) VERIFIED_ORDERS.increment();
			if (javaOrder.size() != source.length) {
				mismatch();
				return false;
			}
			for (int i = 0; i < source.length; i++) {
				if (javaOrder.get(i) != source[data[offset+i] >>> shift]) {
					mismatch();
					return false;
				}
			}
			return true;
		}

		private static void mismatch() {
			MISMATCHES.increment();
			Rustgen.warnOnce("structure jigsaw selection order MISMATCH: verified Java order retained");
		}
	}
}
