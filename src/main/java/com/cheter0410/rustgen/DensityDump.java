package com.cheter0410.rustgen;

import java.lang.reflect.RecordComponent;
import java.util.IdentityHashMap;
import java.util.Map;

import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;

/** Debug: prints a compiled DensitySampler tree (record components, recursively). */
final class DensityDump {
	private DensityDump() {
	}

	static String dump(Object root) {
		StringBuilder sb = new StringBuilder();
		dump(root, 0, sb, new IdentityHashMap<>());
		return sb.toString();
	}

	private static void dump(Object o, int depth, StringBuilder sb, Map<Object, Integer> seen) {
		String pad = "  ".repeat(depth);
		if (o == null) {
			sb.append(pad).append("null\n");
			return;
		}
		Class<?> c = o.getClass();
		String name = c.getName().replace("net.minecraft.world.level.levelgen.", "");
		Integer id = seen.get(o);
		if (id != null) {
			sb.append(pad).append("#").append(id).append(" (shared) ").append(name).append('\n');
			return;
		}
		if (!c.isRecord()) {
			sb.append(pad).append(name).append(o instanceof DensitySampler ? " [opaque sampler]" : "").append('\n');
			return;
		}
		seen.put(o, seen.size());
		sb.append(pad).append("#").append(seen.get(o)).append(' ').append(name);
		StringBuilder kids = new StringBuilder();
		for (RecordComponent rc : c.getRecordComponents()) {
			Object v;
			try {
				var acc = rc.getAccessor();
				acc.setAccessible(true);
				v = acc.invoke(o);
			} catch (ReflectiveOperationException e) {
				v = "?";
			}
			if (v instanceof DensitySampler || (v != null && v.getClass().isRecord() && !(v instanceof Number))) {
				kids.append(pad).append(" .").append(rc.getName()).append('\n');
				int before = kids.length();
				StringBuilder sub = new StringBuilder();
				dump(v, depth + 1, sub, seen);
				kids.append(sub);
			} else if (v instanceof DensitySampler[] arr) {
				kids.append(pad).append(" .").append(rc.getName()).append("[").append(arr.length).append("]\n");
				for (DensitySampler s : arr) {
					StringBuilder sub = new StringBuilder();
					dump(s, depth + 1, sub, seen);
					kids.append(sub);
				}
			} else {
				String s = v == null ? "null" : (v.getClass().isArray() ? v.getClass().getSimpleName() : String.valueOf(v));
				if (s.length() > 60) {
					s = s.substring(0, 60) + "...";
				}
				sb.append(' ').append(rc.getName()).append('=').append(s);
			}
		}
		sb.append('\n').append(kids);
	}
}
