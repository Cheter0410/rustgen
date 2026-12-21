package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.biome.Climate;

/**
 * Amortise Climate.RTree searches over the heights of a biome column.
 *
 * For fixed temperature, humidity, continentalness, erosion and weirdness the
 * squared distance to a leaf is a constant plus its squared depth distance.
 * Leaves with an identical depth interval therefore have the same ordering
 * at every height. Keep the first minimum per interval in vanilla traversal
 * order. A previous vanilla leaf always wins a tie, even if it wasn't first.
 */
public final class ClimateIndex {
	public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("rustgen.climate", "true"))
		&& !"off".equalsIgnoreCase(System.getProperty("rustgen.mode"));
	public static final boolean VERIFY = "verify".equalsIgnoreCase(System.getProperty("rustgen.mode"));
	public static final ClimateIndex UNSUPPORTED = new ClimateIndex();
	static final LongAdder VERIFIED = new LongAdder(), MISMATCHED = new LongAdder();

	// 7 * (2 * LIMIT)^2 fits a signed long. Outside this domain the game's
	// wrapping distance arithmetic need not satisfy the pruning inequalities.
	private static final long LIMIT = 500_000_000L;
	private static final int MAX_GROUPS = 8;
	private final List<Climate.Parameter> depths = new ArrayList<>();
	private final Map<Object, Node> byLeaf = new IdentityHashMap<>();
	private final ThreadLocal<State> states = ThreadLocal.withInitial(State::new);
	private ThreadLocal<Object> last;
	private static final int NODE_INTS = 15;
	private static final int[] AXES = {0, 1, 2, 3, 5, 6};
	private int nodeCount;
	private Node[] leaves;
	private MemorySegment tree;

	private ClimateIndex() {
	}

	private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
		Field f = owner.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	@SuppressWarnings("unchecked")
	public static ClimateIndex create(Climate.ParameterList<?> list) {
		if (!Native.AVAILABLE || list.getClass() != Climate.ParameterList.class || list.values().size() < 64) {
			return UNSUPPORTED;
		}
		try {
			ClimateIndex result = new ClimateIndex();
			Object tree = field(Climate.ParameterList.class, "index").get(list);
			Object root = field(tree.getClass(), "root").get(tree);
			result.last = (ThreadLocal<Object>) field(tree.getClass(), "lastResult").get(tree);
			// Read the actual tree rather than rebuilding it from ParameterList.values(),
			// since sorting and grouping determine the tie order.
			Class<?> branch = root.getClass();
			Class<?> leaf = Class.forName(tree.getClass().getName() + "$Leaf");
			Node top = result.copy(root, field(branch, "children"),
				field(branch.getSuperclass(), "parameterSpace"), field(leaf, "value"));
			result.leaves = new Node[result.byLeaf.size()];
			result.tree = Arena.ofAuto().allocate(ValueLayout.JAVA_INT, (long) result.nodeCount * NODE_INTS);
			result.write(top, 0);
			Rustgen.LOGGER.info("[rustgen] Rust climate index: {} leaves, {} depth intervals", result.byLeaf.size(), result.depths.size());
			return result;
		} catch (ReflectiveOperationException | RuntimeException e) {
			Rustgen.warnOnce("climate index unavailable: " + e);
			return UNSUPPORTED;
		}
	}

	private record Node(Climate.Parameter[] box, Node[] children, int groups, int order, Object leaf, Object value) {
		long horizontal(Climate.TargetPoint t) {
			return square(box[0].distance(t.temperature())) + square(box[1].distance(t.humidity()))
				+ square(box[2].distance(t.continentalness())) + square(box[3].distance(t.erosion()))
				+ square(box[5].distance(t.weirdness())) + square(box[6].distance(0));
		}
	}

	private Node copy(Object source, Field children, Field bounds, Field value) throws ReflectiveOperationException {
		nodeCount++;
		Climate.Parameter[] box = (Climate.Parameter[]) bounds.get(source);
		if (box.length != 7) throw new IllegalArgumentException("unexpected parameter count");
		for (Climate.Parameter p : box) {
			if (!safe(p.min()) || !safe(p.max()) || p.min() > p.max()) throw new IllegalArgumentException("unsupported climate interval");
		}
		if (value.getDeclaringClass().isInstance(source)) {
			int group = depths.indexOf(box[4]);
			if (group < 0) {
				group = depths.size();
				if (group == MAX_GROUPS) throw new IllegalArgumentException("too many depth intervals");
				depths.add(box[4]);
			}
			Node n = new Node(box, null, 1 << group, byLeaf.size(), source, value.get(source));
			byLeaf.put(source, n);
			return n;
		}
		Object[] src = (Object[]) children.get(source);
		Node[] nodes = new Node[src.length];
		int groups = 0;
		for (int i = 0; i < src.length; i++) {
			nodes[i] = copy(src[i], children, bounds, value);
			groups |= nodes[i].groups;
		}
		return new Node(box, nodes, groups, -1, null, null);
	}

	// Preorder, with an exclusive subtree end to skip pruned descendants.
	private int write(Node node, int index) {
		long base = (long) index * NODE_INTS;
		for (int i = 0; i < AXES.length; i++) {
			var interval = node.box[AXES[i]];
			tree.setAtIndex(ValueLayout.JAVA_INT, base + i, (int) interval.min());
			tree.setAtIndex(ValueLayout.JAVA_INT, base + 6 + i, (int) interval.max());
		}
		int end = index + 1;
		if (node.children == null) leaves[node.order] = node;
		else for (Node child : node.children) end = write(child, end);
		tree.setAtIndex(ValueLayout.JAVA_INT, base + 12, node.groups);
		tree.setAtIndex(ValueLayout.JAVA_INT, base + 13, end);
		tree.setAtIndex(ValueLayout.JAVA_INT, base + 14, node.order);
		return end;
	}

	private static boolean safe(long v) {
		return v >= -LIMIT && v <= LIMIT;
	}

	private static long square(long v) {
		return v * v;
	}

	private static final class Column {
		Climate.TargetPoint key;
		final long[] distance = new long[MAX_GROUPS];
		final Node[] best = new Node[MAX_GROUPS];

		boolean matches(Climate.TargetPoint t) {
			return key != null && key.temperature() == t.temperature() && key.humidity() == t.humidity()
				&& key.continentalness() == t.continentalness() && key.erosion() == t.erosion() && key.weirdness() == t.weirdness();
		}

	}

	private static final class State {
		// 4 x 4 climate columns per chunk. The caller typically alternates four z coordinates.
		final MemorySegment result = Arena.ofAuto().allocate(ValueLayout.JAVA_LONG, 2 * MAX_GROUPS);
		final Column[] columns = new Column[16];
		int next;
		Node predicted;

		State() {
			for (int i = 0; i < columns.length; i++) columns[i] = new Column();
		}
	}

	/** Null requests vanilla evaluation. Verification leaves vanilla's lastResult untouched. */
	public Object lookup(Climate.TargetPoint target) {
		State s = states.get();
		Node prev = s.predicted;
		s.predicted = null;
		if (!safe(target.temperature()) || !safe(target.humidity()) || !safe(target.continentalness())
			|| !safe(target.erosion()) || !safe(target.weirdness()) || !safe(target.depth())) return null;
		Object previous = last.get();
		if (prev == null || prev.leaf != previous) prev = byLeaf.get(previous);
		if (previous != null && prev == null) return null;
		int count = depths.size();
		Column c = null;
		for (Column entry : s.columns) {
			if (entry.matches(target)) {
				c = entry;
				break;
			}
		}
		if (c == null) {
			c = s.columns[s.next++ & 15];
			try {
				Native.CLIMATE_COLUMN.invokeExact(tree, nodeCount, (int) target.temperature(), (int) target.humidity(),
					(int) target.continentalness(), (int) target.erosion(), (int) target.weirdness(), s.result);
			} catch (Throwable failure) {
				Rustgen.warnOnce("climate search failed: " + failure);
				return null;
			}
			c.key = null;
			for (int g = 0; g < count; g++) {
				int id = (int) s.result.getAtIndex(ValueLayout.JAVA_LONG, MAX_GROUPS + g);
				if (id < 0 || id >= leaves.length) return null;
				c.distance[g] = s.result.getAtIndex(ValueLayout.JAVA_LONG, g);
				c.best[g] = leaves[id];
			}
			c.key = target;
		}
		Node best = c.best[0];
		long min = c.distance[0] + square(depths.get(0).distance(target.depth()));
		for (int g = 1; g < count; g++) {
			long d = c.distance[g] + square(depths.get(g).distance(target.depth()));
			if (d < min || (d == min && c.best[g].order < best.order)) {
				min = d;
				best = c.best[g];
			}
		}
		if (prev != null && prev != best && prev.horizontal(target) + square(prev.box[4].distance(target.depth())) == min) best = prev;
		s.predicted = best;
		if (!VERIFY) last.set(best.leaf);
		return best.value;
	}

	public void verify(Object actual) {
		Node expected = states.get().predicted;
		if (expected == null) return;
		VERIFIED.increment();
		if (expected.value != actual || last.get() != expected.leaf) {
			MISMATCHED.increment();
			Rustgen.warnOnce("climate MISMATCH: predicted leaf " + expected.order);
		}
	}
}
