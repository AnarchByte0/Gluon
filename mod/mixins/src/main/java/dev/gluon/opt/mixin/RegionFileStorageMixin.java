package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.glfs.GluonGlfs;
import dev.gluon.opt.glfs.GluonGlfsStash;
import dev.gluon.opt.nativeapi.GluonNative;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Routes {@code RegionFileStorage.read} through Rust {@code gluon_mca_read_chunk}
 * (zlib-rs / LZ4 / gzip / external .mcc) with cached 8 KiB headers and cached UTF-8
 * region paths (zero {@code Files.exists} syscall per chunk read).
 */
@Mixin(RegionFileStorage.class)
public abstract class RegionFileStorageMixin {
    @Shadow
    @Final
    private Path folder;

    @Unique
    private final ConcurrentHashMap<Long, byte[]> gluonRegionPathCache = new ConcurrentHashMap<>();

    @Unique
    private byte[] gluonResolveRegionUtf8(ChunkPos pos) {
        long key = ((long) pos.getRegionX() & 0xFFFF_FFFFL) | (((long) pos.getRegionZ() & 0xFFFF_FFFFL) << 32);
        byte[] cached = gluonRegionPathCache.get(key);
        if (cached != null) {
            return cached;
        }
        Path mcaPath = this.folder.resolve("r." + pos.getRegionX() + "." + pos.getRegionZ() + ".mca");
        byte[] utf8 = mcaPath.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8);
        if (gluonRegionPathCache.size() > 256) {
            gluonRegionPathCache.clear();
        }
        gluonRegionPathCache.put(key, utf8);
        return utf8;
    }

    @Inject(
            method = "read(Lnet/minecraft/world/level/ChunkPos;)Lnet/minecraft/nbt/CompoundTag;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void gluon$readChunkFast(ChunkPos pos, CallbackInfoReturnable<CompoundTag> cir) {
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        if (api == null || !runtime.config().anvilIoEnabled) {
            return;
        }
        try {
            byte[] pathUtf8 = gluonResolveRegionUtf8(pos);
            if (runtime.config().glfsEnabled) {
                Optional<byte[]> rawOpt = api.readMcaChunkUtf8(
                        pathUtf8, pos.getRegionLocalX(), pos.getRegionLocalZ());
                if (rawOpt.isPresent()) {
                    byte[] raw = rawOpt.get();
                    Optional<byte[]> glfsOpt = api.extractGlfsV2(raw);
                    if (glfsOpt.isEmpty()) {
                        runtime.stats().recordGlfsExtractFail();
                    } else {
                        Optional<GluonGlfs.DecodedChunk> decoded = GluonGlfs.decode(glfsOpt.get());
                        if (decoded.isEmpty()) {
                            runtime.stats().recordGlfsDecodeFail();
                        } else if (!GluonGlfsStash.put(decoded.get().restTag(), decoded.get().sections(), raw)) {
                            runtime.stats().recordGlfsStashFail();
                        } else {
                            runtime.stats().recordGlfsOk();
                            cir.setReturnValue(decoded.get().restTag());
                            return;
                        }
                    }
                    // GLFS not used: parse the raw bytes we already have (no second disk read).
                    CompoundTag tag = NbtIo.read(
                            new java.io.DataInputStream(new java.io.ByteArrayInputStream(raw)),
                            NbtAccounter.unlimitedHeap());
                    cir.setReturnValue(tag);
                    return;
                }
                // Missing/corrupt/oversized: fall through to vanilla path.
            }
            Optional<CompoundTag> tagOpt = api.readMcaChunkZeroCopy(
                    pathUtf8,
                    pos.getRegionLocalX(),
                    pos.getRegionLocalZ(),
                    in -> NbtIo.read(in, NbtAccounter.unlimitedHeap())
            );
            cir.setReturnValue(tagOpt.orElse(null));
        } catch (Throwable t) {
            runtime.stats().recordAnvilFallback();
            // Let vanilla RegionFileStorage.read handle this chunk.
        }
    }

    @Inject(
            method = "write(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At("RETURN")
    )
    private void gluon$invalidateHeaderOnWrite(ChunkPos pos, CompoundTag tag, CallbackInfo ci) {
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        if (api == null || !runtime.config().anvilIoEnabled) {
            return;
        }
        api.invalidateMcaPathUtf8(gluonResolveRegionUtf8(pos));
    }
}
