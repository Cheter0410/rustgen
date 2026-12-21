package com.cheter0410.rustgen;

import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import net.minecraft.util.RandomSource;

/** Java answers Rust's individual Mth.nextInt requests for the dependent stock sampler. */
final class NativeBiasedHeightRange {
	private NativeBiasedHeightRange() { }

	private static final int PHASE = 3, CURSOR = 4, BOUND = 5;

	private static final class State {
		final int[] words = new int[6];
		final MemorySegment segment = MemorySegment.ofArray(words);
	}

	static int sample(int[] plan, RandomSource random, MethodHandle step, boolean verify, boolean witness) {
		var current = new State();
		var next = new State();
		System.arraycopy(plan, 0, current.words, 0, 3);
		int reply = 0;
		boolean healthy = true;
		while (true) {
			int result = -1;
			if (healthy) {
				System.arraycopy(current.words, 0, next.words, 0, current.words.length);
				try {
					result = (int) step.invokeExact(next.segment, reply);
				} catch (Throwable failure) {
					Rustgen.warnOnce("native biased height step failed: " + failure);
				}
				healthy = (result == 0 && next.words[PHASE] == 4)
					|| (result == 1 && next.words[PHASE] > current.words[PHASE]
						&& next.words[PHASE] <= 3 && next.words[BOUND] > 0);
				if (healthy && witness) NativeHeightRange.BIASED_STEPS.increment();
			}
			if (!healthy || verify) {
				int expected = javaStep(current.words, reply);
				if (healthy && verify) {
					NativeHeightRange.BIASED_VERIFIED.increment();
					if (result != expected || !Arrays.equals(current.words, next.words)) {
						NativeHeightRange.MISMATCHES.increment();
						Rustgen.warnOnce("biased height step MISMATCH: Java continuation retained");
					}
				}
				result = expected;
			} else {
				var previous = current; current = next; next = previous;
			}
			if (result == 0) {
				if (healthy && witness) NativeHeightRange.FINISHED.increment();
				if (healthy && verify) NativeHeightRange.FINISHES_VERIFIED.increment();
				return current.words[CURSOR];
			}
			reply = random.nextInt(current.words[BOUND]);
		}
	}

	private static int javaStep(int[] words, int reply) {
		int lower = words[0], upper = words[1], inner = words[2], phase = words[PHASE];
		int value = words[CURSOR] + reply;
		while (phase < 3) {
			int start = phase == 0 ? lower + inner : lower;
			int end = switch (phase) { case 0 -> upper; case 1 -> value - 1; default -> value - 1 + inner; };
			phase++;
			if (start < end) {
				words[PHASE] = phase;
				words[CURSOR] = start;
				words[BOUND] = end - start + 1;
				return 1;
			}
			value = start;
		}
		words[PHASE] = 4;
		words[CURSOR] = value;
		words[BOUND] = 0;
		return 0;
	}
}
