package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.FeatureFast;
import com.cheter0410.rustgen.RegionSections;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkDependencies;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fast path for block, fluid and heightmap reads in {@code WorldGenRegion}.
 *
 * <p>The region's chunk cache is fixed at construction. For chunks inside the write zone (where vanilla never warns),
 * the chunk that vanilla's {@code getChunk(x, z, EMPTY, true)} would return is looked up once into a flat array; reads
 * there skip the distance/dependency/status checks. Every other read takes the vanilla path unchanged.
 */
@Mixin(WorldGenRegion.class)
public abstract class WorldGenRegionMixin implements RegionSections {
	@Shadow @Final private StaticCache2D<@Nullable ChunkAccess> cache;
	@Shadow @Final private ChunkStep generatingStep;
	@Shadow @Final private ChunkAccess center;
	@Shadow @Final private int centerChunkX;
	@Shadow @Final private int centerChunkZ;
	@Shadow @Final private int writeRadius;

	@Unique private @Nullable ChunkAccess[] wg$chunks;
	@Unique private int wg$minX;
	@Unique private int wg$minZ;
	@Unique private int wg$size;

	@Shadow
	private void warnIfReadOutsideWriteZone(final int chunkX, final int chunkZ) {
		throw new AssertionError();
	}

	@Shadow
	public abstract ChunkAccess getChunk(int chunkX, int chunkZ);

	@Inject(method = "<init>", at = @At("TAIL"))
	private void wg$init(ServerLevel level, StaticCache2D<GenerationChunkHolder> holders, ChunkStep step, ChunkAccess center, CallbackInfo ci) {
		if (!FeatureFast.REGION) {
			return;
		}
		int r = this.writeRadius;
		if (r < 0) {
			return;
		}
		int size = 2 * r + 1;
		ChunkAccess[] chunks = new ChunkAccess[size * size];
		ChunkDependencies deps = this.generatingStep.directDependencies();
		for (int dz = 0; dz < size; dz++) {
			for (int dx = 0; dx < size; dx++) {
				int x = this.centerChunkX - r + dx, z = this.centerChunkZ - r + dz;
				int distance = this.center.getPos().getChessboardDistance(x, z);
				// vanilla getChunk(x, z, EMPTY, true): EMPTY.isOrBefore(any allowed status) is always true
				if (distance < deps.size() && deps.get(distance) != null && this.cache.contains(x, z)) {
					chunks[dz * size + dx] = this.cache.get(x, z);
				}
			}
		}
		this.wg$chunks = chunks;
		this.wg$minX = this.centerChunkX - r;
		this.wg$minZ = this.centerChunkZ - r;
		this.wg$size = size;
	}

	@Override
	public @Nullable ChunkAccess wg$localChunk(final int chunkX, final int chunkZ) {
		ChunkAccess[] chunks = this.wg$chunks;
		if (chunks == null) {
			return null;
		}
		int dx = chunkX - this.wg$minX, dz = chunkZ - this.wg$minZ, size = this.wg$size;
		if (dx < 0 || dz < 0 || dx >= size || dz >= size) {
			return null;
		}
		return chunks[dz * size + dx];
	}

	/**
	 * @author Cheter0410
	 * @reason write-zone fast path; identical result, vanilla path otherwise
	 */
	@Overwrite
	public BlockState getBlockState(final BlockPos pos) {
		int chunkX = SectionPos.blockToSectionCoord(pos.getX());
		int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
		ChunkAccess chunk = this.wg$localChunk(chunkX, chunkZ);
		if (chunk != null) {
			return chunk.getBlockState(pos);
		}
		this.warnIfReadOutsideWriteZone(chunkX, chunkZ);
		return this.getChunk(chunkX, chunkZ).getBlockState(pos);
	}

	/**
	 * @author Cheter0410
	 * @reason write-zone fast path; identical result, vanilla path otherwise
	 */
	@Overwrite
	public FluidState getFluidState(final BlockPos pos) {
		int chunkX = SectionPos.blockToSectionCoord(pos.getX());
		int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
		ChunkAccess chunk = this.wg$localChunk(chunkX, chunkZ);
		if (chunk != null) {
			return chunk.getFluidState(pos);
		}
		this.warnIfReadOutsideWriteZone(chunkX, chunkZ);
		return this.getChunk(chunkX, chunkZ).getFluidState(pos);
	}

	/**
	 * @author Cheter0410
	 * @reason write-zone fast path; identical result, vanilla path otherwise
	 */
	@Overwrite
	public int getHeight(final Heightmap.Types type, final int x, final int z) {
		int chunkX = SectionPos.blockToSectionCoord(x);
		int chunkZ = SectionPos.blockToSectionCoord(z);
		ChunkAccess chunk = this.wg$localChunk(chunkX, chunkZ);
		if (chunk == null) {
			this.warnIfReadOutsideWriteZone(chunkX, chunkZ);
			chunk = this.getChunk(chunkX, chunkZ);
		}
		return chunk.getHeight(type, x & 15, z & 15) + 1;
	}
}
