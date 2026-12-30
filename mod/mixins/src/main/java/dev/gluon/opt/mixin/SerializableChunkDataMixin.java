package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.mixin.glfs.GluonGlfs;
import dev.gluon.opt.mixin.glfs.GluonGlfsStash;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Optional;

/**
 * Swaps in GLFS-decoded section data after vanilla {@code parse} ran on the
 * rest-of-chunk tag (whose {@code sections} list is empty). Any failure here
 * re-parses the retained raw NBT bytes through the untouched vanilla path.
 */
@Mixin(SerializableChunkData.class)
public abstract class SerializableChunkDataMixin {
    @Unique
    private static final ThreadLocal<Boolean> GLUON_REPARSING = ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Inject(method = "parse", at = @At("RETURN"), cancellable = true)
    private static void gluon$applyGlfs(
            LevelHeightAccessor level,
            PalettedContainerFactory factory,
            CompoundTag tag,
            CallbackInfoReturnable<SerializableChunkData> cir) {
        if (GLUON_REPARSING.get()) {
            return;
        }
        SerializableChunkData original = cir.getReturnValue();
        GluonGlfsStash.Pending pending = GluonGlfsStash.take(tag);
        if (pending == null) {
            return;
        }
        Optional<List<SerializableChunkData.SectionData>> built =
                GluonGlfs.buildSectionData(factory, pending.sections());
        if (built.isPresent()) {
            cir.setReturnValue(new SerializableChunkData(
                    original.containerFactory(),
                    original.chunkPos(),
                    original.minSectionY(),
                    original.lastUpdateTime(),
                    original.inhabitedTime(),
                    original.chunkStatus(),
                    original.blendingData(),
                    original.retroGen(),
                    original.upgradeData(),
                    original.heightmaps(),
                    original.packedTicks(),
                    original.postProcessingSections(),
                    original.lightCorrect(),
                    built.get(),
                    original.noiseBiomeChunk(),
                    original.entities(),
                    original.blockEntities(),
                    original.structureData()));
            return;
        }
        GluonRuntime.get().stats().recordGlfsFallback();
        try {
            GLUON_REPARSING.set(Boolean.TRUE);
            CompoundTag fullTag = NbtIo.read(
                    new java.io.DataInputStream(new ByteArrayInputStream(pending.rawNbt())),
                    NbtAccounter.unlimitedHeap());
            cir.setReturnValue(SerializableChunkData.parse(level, factory, fullTag));
        } catch (Throwable t) {
            throw new IllegalStateException("GLFS rebuild and vanilla reparse both failed", t);
        } finally {
            GLUON_REPARSING.set(Boolean.FALSE);
        }
    }
}
