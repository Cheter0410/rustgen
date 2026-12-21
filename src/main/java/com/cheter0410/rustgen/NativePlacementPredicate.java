package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.levelgen.blockpredicates.AllOfPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.AnyOfPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.CombiningPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.NotPredicate;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust boolean control flow; the original predicate objects still own all world-dependent leaf work. */
public final class NativePlacementPredicate {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.placementPredicate");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.placementPredicateWitness");
	private static final int LEAF = 0, ALL = 1, ANY = 2, NOT = 3, INVALID = -2;
	private static final int MAX_NODES = 256, MAX_DEPTH = 48, WIDTH = 3;
	private static final Class<?> SMALL = List.of(Boolean.TRUE).getClass(), MANY = List.of().getClass();
	private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();
	static final LongAdder LIVE = new LongAdder(), VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();

	private NativePlacementPredicate() { }

	private record Hooks(MethodHandle run, MemorySegment leaf, VarHandle children, VarHandle child) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_stock_placement_predicate_v1");
				if (symbol.isEmpty()) return null;
				var caller = MethodHandles.lookup();
				var linker = Linker.nativeLinker();
				return new Hooks(
					linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS)),
					linker.upcallStub(caller.findStatic(NativePlacementPredicate.class, "leaf",
						MethodType.methodType(int.class, int.class)),
						FunctionDescriptor.of(JAVA_INT, JAVA_INT), Arena.global()),
					MethodHandles.privateLookupIn(CombiningPredicate.class, caller)
						.findVarHandle(CombiningPredicate.class, "predicates", List.class),
					MethodHandles.privateLookupIn(NotPredicate.class, caller)
						.findVarHandle(NotPredicate.class, "predicate", BlockPredicate.class));
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native placement predicate unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	public static final class Plan {
		private final BlockPredicate[] leaves;
		private final int[] nodes;
		private final MemorySegment memory;

		private Plan(BlockPredicate[] leaves, int[] nodes, MemorySegment memory) {
			this.leaves = leaves;
			this.nodes = nodes;
			this.memory = memory;
		}
	}
	private static final Plan JAVA = new Plan(null, null, null);

	public static boolean enabled() {
		return ENABLED && NativeSurface.MODE != NativeSurface.Mode.OFF && StockFeatureScope.verified()
			&& Hooks.INSTANCE != null;
	}

	private static int shape(BlockPredicate predicate) {
		var type = predicate.getClass();
		if (type == AllOfPredicate.class) return ALL;
		if (type == AnyOfPredicate.class) return ANY;
		return type == NotPredicate.class ? NOT : LEAF;
	}

	public static Plan snapshot(BlockPredicate root) {
		if (root == null || shape(root) == LEAF) return JAVA;
		var builder = new PlanBuilder();
		if (!builder.add(root, 0)) return JAVA;
		int[] nodes = java.util.Arrays.copyOf(builder.nodes, builder.length * WIDTH);
		return new Plan(builder.leaves.toArray(BlockPredicate[]::new), nodes,
			Arena.ofAuto().allocateFrom(JAVA_INT, nodes).asReadOnly());
	}

	private static final class PlanBuilder {
		final ArrayList<BlockPredicate> leaves = new ArrayList<>();
		final int[] nodes = new int[MAX_NODES * WIDTH];
		int length;

		boolean add(BlockPredicate predicate, int depth) {
			if (predicate == null || depth > MAX_DEPTH || length == MAX_NODES) return false;
			int at = WIDTH * length++;
			int op = shape(predicate);
			nodes[at] = op;
			if (op == LEAF) {
				nodes[at + 1] = leaves.size();
				leaves.add(predicate); // no call to an unselected leaf, including custom leaf types
			} else if (op == NOT) {
				nodes[at + 1] = 1;
				if (!add((BlockPredicate) Hooks.INSTANCE.child.get(predicate), depth + 1)) return false;
			} else {
				var children = (List<?>) Hooks.INSTANCE.children.get(predicate);
				if (children == null || (children.getClass() != SMALL && children.getClass() != MANY)
					|| children.size() > MAX_NODES - length) return false;
				nodes[at + 1] = children.size();
				for (Object child : children) {
					if (!(child instanceof BlockPredicate p) || !add(p, depth + 1)) return false;
				}
			}
			nodes[at + 2] = length;
			return true;
		}
	}

	/** Null is only returned before observing the Java level or a predicate leaf. */
	public static Boolean tryTest(Plan plan, PlacementContext context, BlockPos pos) {
		if (plan == JAVA || context == null) return null;
		var call = new Call(plan, context.getLevel(), pos, NativeSurface.MODE == NativeSurface.Mode.VERIFY);
		if (call.trace == null) {
			if (WITNESS) LIVE.increment();
			int result = run(call);
			if (call.failure != null) throw unchecked(call.failure);
			if (result == 0 || result == 1) return result == 1;
			throw new IllegalStateException("invalid native placement predicate result " + result);
		}

		// A single live Java traversal is authoritative in verify mode. Rust replays
		// only the already observed leaves, never making a second world query.
		boolean reference = javaReference(call, 0);
		int result = run(call);
		VERIFIED.increment();
		if (result != (reference ? 1 : 0) || call.replayed != call.observed) {
			MISMATCHES.increment();
			Rustgen.warnOnce("placement predicate MISMATCH: Java result retained");
		}
		return reference;
	}

	private static boolean javaReference(Call c, int at) {
		int[] nodes = c.plan.nodes;
		int op = nodes[at * WIDTH], arg = nodes[at * WIDTH + 1];
		if (op == LEAF) {
			boolean answer = c.plan.leaves[arg].test(c.level, c.pos);
			c.trace[c.observed++] = (arg << 1) | (answer ? 1 : 0);
			return answer;
		}
		if (op == NOT) return !javaReference(c, at + 1);
		boolean stopOn = op == ANY;
		for (int i = 0, next = at + 1; i < arg; i++, next = nodes[next * WIDTH + 2]) {
			if (javaReference(c, next) == stopOn) return stopOn;
		}
		return !stopOn;
	}

	private static int run(Call call) {
		var previous = CURRENT.get();
		CURRENT.set(call);
		try {
			var hooks = Hooks.INSTANCE;
			return (int) hooks.run.invokeExact(call.plan.memory, call.plan.nodes.length / WIDTH, hooks.leaf);
		} catch (Throwable failure) {
			if (call.trace != null) return INVALID;
			throw unchecked(failure); // a callback may already have performed observable world work
		} finally {
			if (previous == null) CURRENT.remove();
			else CURRENT.set(previous);
		}
	}

	private static int leaf(int index) {
		var c = CURRENT.get();
		if (c == null || index < 0 || index >= c.plan.leaves.length) return INVALID;
		if (c.trace != null) {
			if (c.replayed >= c.observed) return INVALID;
			int entry = c.trace[c.replayed++];
			return (entry >>> 1) == index ? (entry & 1) : INVALID;
		}
		try {
			return c.plan.leaves[index].test(c.level, c.pos) ? 1 : 0;
		} catch (Throwable failure) {
			c.failure = failure;
			return -1;
		}
	}

	@SuppressWarnings("unchecked")
	private static <T extends Throwable> RuntimeException unchecked(Throwable failure) throws T {
		throw (T) failure;
	}

	private static final class Call {
		final Plan plan;
		final LevelAccessor level;
		final BlockPos pos;
		final int[] trace;
		int observed, replayed;
		Throwable failure;

		Call(Plan plan, LevelAccessor level, BlockPos pos, boolean verify) {
			this.plan = plan;
			this.level = level;
			this.pos = pos;
			this.trace = verify ? new int[plan.leaves.length] : null;
		}
	}
}
