package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.cheter0410.rustgen.NativeStructureStartOrder;
import com.cheter0410.rustgen.NativeStructureStartOrder.Cursor;
import java.util.ArrayList;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureSet.StructureSelectionEntry;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkGenerator.class)
abstract class StructureStartOrderMixin {
	@Shadow
	private boolean tryGenerateStructure(StructureSelectionEntry entry, StructureManager manager, RegistryAccess registry,
			RandomState random, StructureTemplateManager templates, long seed, ChunkAccess chunk, ChunkPos pos,
			ResourceKey<Level> dimension, Climate.Sampler sampler) {
		throw new AssertionError();
	}

	@Inject(method = "lambda$createStructures$0", at = @At(value = "NEW",
		target = "net/minecraft/world/level/levelgen/WorldgenRandom"), cancellable = true)
	private void rustgen$chooseWeightedStart(StructureManager manager, ChunkAccess chunk, ChunkGeneratorStructureState state,
			ChunkPos pos, RegistryAccess registry, RandomState random, StructureTemplateManager templates,
			ResourceKey<Level> dimension, Climate.Sampler sampler, Holder<StructureSet> set, CallbackInfo callback,
			@Local ArrayList<StructureSelectionEntry> available, @Share("startOrder") LocalRef<Cursor> verification) {
		boolean direct = NativeStructureStartOrder.direct();
		boolean verify = NativeStructureStartOrder.verify();
		if ((!direct && !verify) || ((Object) this).getClass() != NoiseBasedChunkGenerator.class
				|| state.getClass() != ChunkGeneratorStructureState.class) return;
		Cursor cursor = NativeStructureStartOrder.cursor(state.getLevelSeed(), pos, available);
		if (cursor == null) return;
		if (verify) {
			verification.set(cursor);
			return;
		}
		while (cursor.hasNext()) {
			if (tryGenerateStructure(cursor.next(), manager, registry, random, templates,
					state.getLevelSeed(), chunk, pos, dimension, sampler)) break;
		}
		callback.cancel();
	}

	@WrapOperation(method = "lambda$createStructures$0", at = @At(value = "INVOKE", ordinal = 1,
		target = "Lnet/minecraft/world/level/chunk/ChunkGenerator;tryGenerateStructure(Lnet/minecraft/world/level/levelgen/structure/StructureSet$StructureSelectionEntry;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/core/RegistryAccess;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;JLnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/world/level/biome/Climate$Sampler;)Z"))
	private boolean rustgen$verifyWeightedStart(ChunkGenerator owner, StructureSelectionEntry entry,
			StructureManager manager, RegistryAccess registry, RandomState random, StructureTemplateManager templates,
			long seed, ChunkAccess chunk, ChunkPos pos, ResourceKey<Level> dimension, Climate.Sampler sampler,
			Operation<Boolean> original, @Share("startOrder") LocalRef<Cursor> verification) {
		Cursor cursor = verification.get();
		if (cursor != null) NativeStructureStartOrder.check(cursor, entry);
		return original.call(owner, entry, manager, registry, random, templates, seed, chunk, pos, dimension, sampler);
	}
}
