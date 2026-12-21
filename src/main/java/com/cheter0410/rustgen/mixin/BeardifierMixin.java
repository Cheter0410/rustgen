package com.cheter0410.rustgen.mixin;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

import com.cheter0410.rustgen.BeardStats;
import com.cheter0410.rustgen.NativeBeard;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Exact fast path for {@code Beardifier.sampleVolume} (step-1 y volumes).
 *
 * <p>Vanilla sums, for every block in the affected box, the contribution of every rigid piece and junction. Each of
 * them is exactly 0 outside a small neighbourhood (beard kernel: 12 blocks; bury: radius 6, encapsulate: radius 12),
 * so per column only the pieces close enough in x/z are visited, each over its own y range. Per block the
 * contributions are still added in the original order; the skipped terms are +0.0F, and the running sum can never be
 * -0.0F (it starts at +0.0F and a nonzero sum that cancels rounds to +0.0F), so skipping them is exact.
 */
@Mixin(Beardifier.class)
public abstract class BeardifierMixin implements NativeBeard.Direct {
	@Shadow
	@Final
	private List<Beardifier.Rigid> pieces;

	@Shadow @Final private static float[] BEARD_KERNEL;

	@Shadow
	@Final
	private List<JigsawJunction> junctions;

	@Shadow
	@Final
	private @Nullable BoundingBox affectedBox;

	@Shadow
	private static float getBuryContribution(final float dx, final float dy, final float dz) {
		throw new AssertionError();
	}

	@Shadow
	private static float getBeardContribution(final int dx, final int dy, final int dz, final int yToGround) {
		throw new AssertionError();
	}

	@Shadow
	private float sampleValueUnchecked(final int blockX, final int blockY, final int blockZ) {
		throw new AssertionError();
	}

	@Inject(method = "sampleVolume", at = @At("HEAD"), cancellable = true)
	private void wg$sampleVolume(SamplerContext context, DensityBuffer out, DensityVolume volume, CallbackInfo ci) {
		if (!BeardStats.ENABLED || volume.stepBlockY() != 1) {
			return;
		}
		ci.cancel();
		out.fill(0.0F);
		this.wg$sampleBeard(volume, out, null);
	}

	@Override
	public boolean wg$beardDirect(DensityVolume volume, MemorySegment target) {
		return BeardStats.ENABLED && volume.stepBlockY() == 1 && this.wg$sampleBeard(volume, null, target);
	}

	@Unique
	private boolean wg$sampleBeard(DensityVolume volume, @Nullable DensityBuffer out, @Nullable MemorySegment target) {
		BoundingBox box = this.affectedBox;
		if (box == null || !volume.intersects(box)) {
			return false;
		}
		int minX = Math.floorDiv(Math.max(0, box.minX() - volume.minBlockX()), volume.stepBlockX());
		int minY = Math.max(0, box.minY() - volume.minBlockY());
		int minZ = Math.floorDiv(Math.max(0, box.minZ() - volume.minBlockZ()), volume.stepBlockZ());
		int maxX = Math.min(volume.sizeX() - 1, Math.floorDiv(box.maxX() - volume.minBlockX(), volume.stepBlockX()));
		int maxY = Math.min(volume.sizeY() - 1, box.maxY() - volume.minBlockY());
		int maxZ = Math.min(volume.sizeZ() - 1, Math.floorDiv(box.maxZ() - volume.minBlockZ(), volume.stepBlockZ()));
		int baseY = volume.minBlockY();
		int y0 = baseY + minY, y1 = baseY + maxY;
		List<Beardifier.Rigid> pieces = this.pieces;
		List<JigsawJunction> junctions = this.junctions;
		// In verify, start with nonzero bytes so freshly allocated or previously
		// zeroed storage cannot hide unwritten positions in the direct buffer.
		if (BeardStats.VERIFY && target != null) {
			target.fill((byte) 0x5a);
		}
		long nativeTerms = NativeBeard.sample(volume, out, target, BEARD_KERNEL, pieces, junctions, minX, maxX, minY, maxY, minZ, maxZ);
		if (nativeTerms >= 0) {
			if (BeardStats.VERIFY) {
				boolean direct = target != null;
				// The ordinary sampler starts with out.fill(0); direct must
				// also prove +0 outside the clipped box, bit for bit.
				for (int z = direct ? 0 : minZ; z <= (direct ? volume.sizeZ() - 1 : maxZ); z++) {
					for (int x = direct ? 0 : minX; x <= (direct ? volume.sizeX() - 1 : maxX); x++) {
						int bx = volume.blockX(x), bz = volume.blockZ(z);
						boolean inColumn = x >= minX && x <= maxX && z >= minZ && z <= maxZ;
						for (int y = direct ? 0 : minY; y <= (direct ? volume.sizeY() - 1 : maxY); y++) {
							int index = volume.indexUnchecked(x, y, z);
							float actual = target != null ? target.getAtIndex(ValueLayout.JAVA_FLOAT, index) : out.get(index);
							float java = inColumn && y >= minY && y <= maxY ? this.sampleValueUnchecked(bx, baseY + y, bz) : 0.0F;
							if (Float.floatToRawIntBits(java) != Float.floatToRawIntBits(actual)) {
								BeardStats.mismatch(bx, baseY + y, bz, actual, java);
							}
						}
					}
				}
			}
			BeardStats.recordNative((long) (maxX - minX + 1) * (maxZ - minZ + 1) * (maxY - minY + 1) * (pieces.size() + junctions.size()), nativeTerms);
			return true;
		}
		if (out == null) return false; // BlockDensity will re-enter via the normal Java sampler.
		float[] acc = new float[maxY - minY + 1];
		boolean verify = BeardStats.VERIFY;
		long terms = 0;

		for (int z = minZ; z <= maxZ; z++) {
			int bz = volume.blockZ(z);
			for (int x = minX; x <= maxX; x++) {
				int bx = volume.blockX(x);
				java.util.Arrays.fill(acc, 0.0F);
				for (int p = 0, n = pieces.size(); p < n; p++) {
					Beardifier.Rigid rigid = pieces.get(p);
					BoundingBox b = rigid.box();
					int dx = Math.max(0, Math.max(b.minX() - bx, bx - b.maxX()));
					int dz = Math.max(0, Math.max(b.minZ() - bz, bz - b.maxZ()));
					int groundY = b.minY() + rigid.groundLevelDelta();
					int lo, hi;
					switch (rigid.terrainAdjustment()) {
						case NONE -> {
							continue;
						}
						case BURY -> {
							if (dx * dx + dz * dz >= 36) {
								continue;
							}
							lo = groundY - 12;
							hi = groundY + 12;
						}
						case BEARD_THIN -> {
							if (dx >= 12 || dz >= 12) {
								continue;
							}
							lo = groundY - 12;
							hi = groundY + 11;
						}
						case BEARD_BOX -> {
							if (dx >= 12 || dz >= 12) {
								continue;
							}
							lo = Math.min(groundY, b.maxY()) - 12;
							hi = Math.max(groundY, b.maxY()) + 12;
						}
						case ENCAPSULATE -> {
							if (dx * dx + dz * dz >= 144) {
								continue;
							}
							lo = b.minY() - 12;
							hi = b.maxY() + 12;
						}
						default -> throw new IllegalStateException();
					}
					lo = Math.max(lo, y0);
					hi = Math.min(hi, y1);
					for (int by = lo; by <= hi; by++) {
						int dyToGround = by - groundY;
						float c = switch (rigid.terrainAdjustment()) {
							case BURY -> getBuryContribution(dx, dyToGround / 2.0F, dz);
							case BEARD_THIN -> getBeardContribution(dx, dyToGround, dz, dyToGround) * 0.8F;
							case BEARD_BOX -> getBeardContribution(dx, Math.max(0, Math.max(groundY - by, by - b.maxY())), dz, dyToGround) * 0.8F;
							case ENCAPSULATE -> {
								int dy = Math.max(0, Math.max(b.minY() - by, by - b.maxY()));
								yield getBuryContribution(dx / 2.0F, dy / 2.0F, dz / 2.0F) * 0.8F;
							}
							default -> throw new IllegalStateException();
						};
						acc[by - y0] += c;
					}
					terms += Math.max(0, hi - lo + 1);
				}
				for (int j = 0, n = junctions.size(); j < n; j++) {
					JigsawJunction junction = junctions.get(j);
					int dx = bx - junction.getSourceX();
					int dz = bz - junction.getSourceZ();
					if (dx < -12 || dx >= 12 || dz < -12 || dz >= 12) {
						continue;
					}
					int gy = junction.getSourceGroundY();
					int lo = Math.max(gy - 12, y0), hi = Math.min(gy + 11, y1);
					for (int by = lo; by <= hi; by++) {
						int dy = by - gy;
						acc[by - y0] += getBeardContribution(dx, dy, dz, dy) * 0.4F;
					}
					terms += Math.max(0, hi - lo + 1);
				}
				for (int y = minY; y <= maxY; y++) {
					int index = volume.indexUnchecked(x, y, z);
					float v = acc[y - minY];
					if (verify) {
						float java = this.sampleValueUnchecked(bx, baseY + y, bz);
						if (Float.floatToRawIntBits(java) != Float.floatToRawIntBits(v)) {
							BeardStats.mismatch(bx, baseY + y, bz, v, java);
						}
					}
					out.set(index, v);
				}
			}
		}
		BeardStats.record((long) (maxX - minX + 1) * (maxZ - minZ + 1) * (maxY - minY + 1) * (pieces.size() + junctions.size()), terms);
		return true;
	}
}
