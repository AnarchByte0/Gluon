package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.nativeapi.GluonNative;
import dev.gluon.opt.section.GluonBitStorageDedup;
import dev.gluon.opt.section.GluonSectionSweeper;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;

/**
 * Offloads idle {@link PalettedContainer} {@link SimpleBitStorage} backing arrays
 * into Gluon's Rust off-heap LZ4 store and transparently decompresses on access.
 *
 * Uses cached reflection for package-private {@code PalettedContainer$Data} to
 * remain cleanly cross-loader without split-package conflicts.
 */
@Mixin(PalettedContainer.class)
public abstract class PalettedContainerMixin implements GluonSectionSweeper.CompressibleSection {
    @Unique
    private static final boolean GLUON_REFLECT_OK;
    @Unique
    private static final Field GLUON_DATA_FIELD;
    @Unique
    private static final Field GLUON_DATA_CONFIG_FIELD;
    @Unique
    private static final Field GLUON_DATA_STORAGE_FIELD;
    @Unique
    private static final Field GLUON_DATA_PALETTE_FIELD;
    @Unique
    private static final Constructor<?> GLUON_DATA_CTOR;

    static {
        boolean ok = false;
        Field dataF = null;
        Field cfgF = null;
        Field storageF = null;
        Field paletteF = null;
        Constructor<?> ctor = null;
        try {
            dataF = PalettedContainer.class.getDeclaredField("data");
            dataF.setAccessible(true);
            Class<?> dataClass = Class.forName("net.minecraft.world.level.chunk.PalettedContainer$Data");
            cfgF = dataClass.getDeclaredField("configuration");
            cfgF.setAccessible(true);
            storageF = dataClass.getDeclaredField("storage");
            storageF.setAccessible(true);
            paletteF = dataClass.getDeclaredField("palette");
            paletteF.setAccessible(true);
            ctor = dataClass.getDeclaredConstructor(cfgF.getType(), BitStorage.class, paletteF.getType());
            ctor.setAccessible(true);
            ok = true;
        } catch (Throwable ignored) {
            ok = false;
        }
        GLUON_REFLECT_OK = ok;
        GLUON_DATA_FIELD = dataF;
        GLUON_DATA_CONFIG_FIELD = cfgF;
        GLUON_DATA_STORAGE_FIELD = storageF;
        GLUON_DATA_PALETTE_FIELD = paletteF;
        GLUON_DATA_CTOR = ctor;
    }

    @Shadow
    @Final
    @Mutable
    private ThreadingDetector threadingDetector;

    @Unique
    private static final ThreadingDetector GLUON_SHARED_DETECTOR = new ThreadingDetector("GluonShared");

    @Unique
    private volatile long gluonHandle = 0L;
    @Unique
    private volatile boolean gluonCowShared = false;
    @Unique
    private volatile boolean gluonRegistered = false;
    @Unique
    private volatile long gluonLastAccessMs = System.currentTimeMillis();
    @Unique
    private int gluonBits = 0;
    @Unique
    private int gluonSize = 0;

    @Unique
    private void gluonRegisterIfNeeded() {
        // Off-heap ZeroBitStorage swap is unsafe on client: mesher/renderer can
        // observe the placeholder storage lock-free and read all palette[0].
        if (GluonRuntime.isClientSide()) {
            return;
        }
        if (!this.gluonRegistered && GLUON_REFLECT_OK && gluonEstimateRawBytes() > 0) {
            this.gluonRegistered = true;
            GluonRuntime.get().sweeper().register(this);
        }
    }

    @Inject(method = "<init>*", at = @At("RETURN"))
    private void gluon$registerOnConstruct(CallbackInfo ci) {
        if (GluonRuntime.get().config().stripThreadingDetector) {
            this.threadingDetector = GLUON_SHARED_DETECTOR;
        }
        gluonRegisterIfNeeded();
    }

    @Inject(method = "acquire()V", at = @At("HEAD"), cancellable = true)
    private void gluon$skipAcquire(CallbackInfo ci) {
        if (GluonRuntime.get().config().stripThreadingDetector) {
            ci.cancel();
        }
    }

    @Inject(method = "release()V", at = @At("HEAD"), cancellable = true)
    private void gluon$skipRelease(CallbackInfo ci) {
        if (GluonRuntime.get().config().stripThreadingDetector) {
            ci.cancel();
        }
    }

    @Inject(
            method = "<init>(Lnet/minecraft/world/level/chunk/Strategy;Lnet/minecraft/world/level/chunk/Configuration;Lnet/minecraft/util/BitStorage;Lnet/minecraft/world/level/chunk/Palette;)V",
            at = @At("RETURN")
    )
    private void gluon$internOnUnpackConstruct(CallbackInfo ci) {
        gluonTryInternStorage();
    }

    @Inject(
            method = "<init>(Lnet/minecraft/world/level/chunk/PalettedContainer;)V",
            at = @At("RETURN")
    )
    private void gluon$internOnCopyConstruct(CallbackInfo ci) {
        gluonTryInternStorage();
    }

    @Unique
    private void gluonEnsureDecompressed() {
        this.gluonLastAccessMs = System.currentTimeMillis();
        if (this.gluonHandle == 0L) {
            return;
        }
        synchronized (this) {
            long handle = this.gluonHandle;
            if (handle == 0L) {
                return;
            }
            GluonRuntime runtime = GluonRuntime.get();
            GluonNative api = runtime.nativeApi();
            if (api == null) {
                this.gluonHandle = 0L;
                runtime.stats().recordSectionFallback();
                return;
            }
            try {
                Optional<byte[]> bytesOpt = api.loadSection(handle);
                if (bytesOpt.isEmpty()) {
                    this.gluonHandle = 0L;
                    runtime.stats().recordSectionFallback();
                    return;
                }
                byte[] rawBytes = bytesOpt.get();
                int longCount = rawBytes.length / 8;
                long[] longs = new long[longCount];
                ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer().get(longs);

                Object cur = GLUON_DATA_FIELD.get(this);
                Object cfg = GLUON_DATA_CONFIG_FIELD.get(cur);
                Object palette = GLUON_DATA_PALETTE_FIELD.get(cur);
                SimpleBitStorage restored = new SimpleBitStorage(this.gluonBits, this.gluonSize, longs);
                Object nextData = GLUON_DATA_CTOR.newInstance(cfg, restored, palette);
                GLUON_DATA_FIELD.set(this, nextData);

                runtime.sweeper().untrackCompressed(handle);
                api.freeSection(handle);
                this.gluonHandle = 0L;
                this.gluonCowShared = false;
                this.gluonRegistered = false;
                gluonRegisterIfNeeded();
            } catch (Throwable t) {
                runtime.stats().recordSectionFallback();
            }
        }
    }

    @Override
    public long gluonLastAccessMs() {
        return this.gluonLastAccessMs;
    }

    @Override
    public boolean gluonIsCompressed() {
        return this.gluonHandle != 0L;
    }

    @Unique
    private static final ValueLayout.OfLong GLUON_LE_LONG =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @Override
    public int gluonEstimateRawBytes() {
        if (!GLUON_REFLECT_OK || !GluonRuntime.get().config().sectionOffheapEnabled || this.gluonHandle != 0L) {
            return 0;
        }
        try {
            Object cur = GLUON_DATA_FIELD.get(this);
            if (cur == null) {
                return 0;
            }
            Object storageObj = GLUON_DATA_STORAGE_FIELD.get(cur);
            if (!(storageObj instanceof SimpleBitStorage sbs)) {
                return 0;
            }
            long[] raw = sbs.getRaw();
            return raw.length >= GluonRuntime.get().config().sectionMinLongs ? raw.length * 8 : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public int gluonCopyRawTo(MemorySegment dst, long offset, int maxBytes) {
        if (!GLUON_REFLECT_OK || !GluonRuntime.get().config().sectionOffheapEnabled) {
            return 0;
        }
        synchronized (this) {
            if (this.gluonHandle != 0L) {
                return 0;
            }
            try {
                Object cur = GLUON_DATA_FIELD.get(this);
                if (cur == null) {
                    return 0;
                }
                Object storageObj = GLUON_DATA_STORAGE_FIELD.get(cur);
                if (!(storageObj instanceof SimpleBitStorage sbs)) {
                    if (storageObj instanceof BitStorage bs && bs.getBits() > 0) {
                        GluonRuntime.get().stats().recordSectionFallback();
                    }
                    return 0;
                }
                long[] raw = sbs.getRaw();
                int byteLen = raw.length * 8;
                if (raw.length < GluonRuntime.get().config().sectionMinLongs || byteLen > maxBytes) {
                    return 0; // Skip tiny or concurrently resized containers.
                }
                this.gluonBits = sbs.getBits();
                this.gluonSize = sbs.getSize();
                MemorySegment.copy(raw, 0, dst, GLUON_LE_LONG, offset, raw.length);
                return byteLen;
            } catch (Throwable t) {
                GluonRuntime.get().stats().recordSectionFallback();
                return 0;
            }
        }
    }

    @Override
    public void gluonMarkCompressed(long handle, long expectedAccessMs) {
        if (handle == 0L || !GLUON_REFLECT_OK) {
            return;
        }
        if (GluonRuntime.isClientSide()) {
            GluonNative api = GluonRuntime.get().nativeApi();
            if (api != null) {
                api.freeSection(handle);
            }
            return;
        }
        GluonNative api = GluonRuntime.get().nativeApi();
        synchronized (this) {
            if (this.gluonHandle != 0L || this.gluonLastAccessMs != expectedAccessMs) {
                if (api != null) {
                    api.freeSection(handle);
                }
                return;
            }
            try {
                Object cur = GLUON_DATA_FIELD.get(this);
                if (cur == null || !(GLUON_DATA_STORAGE_FIELD.get(cur) instanceof SimpleBitStorage)) {
                    if (api != null) {
                        api.freeSection(handle);
                    }
                    return;
                }
                Object cfg = GLUON_DATA_CONFIG_FIELD.get(cur);
                Object palette = GLUON_DATA_PALETTE_FIELD.get(cur);
                Object nextData = GLUON_DATA_CTOR.newInstance(cfg, new ZeroBitStorage(this.gluonSize), palette);
                GLUON_DATA_FIELD.set(this, nextData);
                this.gluonHandle = handle;
                this.gluonRegistered = false;
            } catch (Throwable t) {
                if (api != null) {
                    api.freeSection(handle);
                }
                GluonRuntime.get().stats().recordSectionFallback();
            }
        }
    }

    @Inject(method = "get(III)Ljava/lang/Object;", at = @At("HEAD"))
    private void gluon$onGet3(int x, int y, int z, CallbackInfoReturnable<?> cir) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "get(I)Ljava/lang/Object;", at = @At("HEAD"))
    private void gluon$onGet1(int idx, CallbackInfoReturnable<?> cir) {
        gluonEnsureDecompressed();
    }

    @Unique
    private void gluonEnsureMutable() {
        if (!this.gluonCowShared || !GLUON_REFLECT_OK) {
            return;
        }
        synchronized (this) {
            if (!this.gluonCowShared) {
                return;
            }
            try {
                Object cur = GLUON_DATA_FIELD.get(this);
                if (cur != null && GLUON_DATA_STORAGE_FIELD.get(cur) instanceof SimpleBitStorage sbs) {
                    Object cfg = GLUON_DATA_CONFIG_FIELD.get(cur);
                    Object palette = GLUON_DATA_PALETTE_FIELD.get(cur);
                    SimpleBitStorage cloned = new SimpleBitStorage(sbs.getBits(), sbs.getSize(), sbs.getRaw().clone());
                    Object nextData = GLUON_DATA_CTOR.newInstance(cfg, cloned, palette);
                    GLUON_DATA_FIELD.set(this, nextData);
                }
                this.gluonCowShared = false;
            } catch (Throwable t) {
                GluonRuntime.get().stats().recordSectionFallback();
                this.gluonCowShared = false;
            }
        }
    }

    @Unique
    private void gluonTryInternStorage() {
        if (!GLUON_REFLECT_OK || !GluonRuntime.get().config().cowDedupEnabled || this.gluonHandle != 0L) {
            return;
        }
        synchronized (this) {
            if (this.gluonHandle != 0L) {
                return;
            }
            try {
                Object cur = GLUON_DATA_FIELD.get(this);
                if (cur == null || !(GLUON_DATA_STORAGE_FIELD.get(cur) instanceof SimpleBitStorage sbs)) {
                    return;
                }
                long[] raw = sbs.getRaw();
                if (raw.length < GluonRuntime.get().config().sectionMinLongs) {
                    return;
                }
                long[] canonical = GluonBitStorageDedup.intern(raw);
                if (canonical != raw) {
                    Object cfg = GLUON_DATA_CONFIG_FIELD.get(cur);
                    Object palette = GLUON_DATA_PALETTE_FIELD.get(cur);
                    SimpleBitStorage shared = new SimpleBitStorage(sbs.getBits(), sbs.getSize(), canonical);
                    Object nextData = GLUON_DATA_CTOR.newInstance(cfg, shared, palette);
                    GLUON_DATA_FIELD.set(this, nextData);
                }
                this.gluonCowShared = true;
            } catch (Throwable ignored) {
                // Non-fatal: keep container unshared.
            }
        }
    }

    @Inject(method = "onResize(ILjava/lang/Object;)I", at = @At("HEAD"))
    private void gluon$onResize(int bits, Object value, CallbackInfoReturnable<Integer> cir) {
        gluonEnsureDecompressed();
        gluonEnsureMutable();
    }

    @Inject(method = "onResize(ILjava/lang/Object;)I", at = @At("RETURN"))
    private void gluon$afterResize(int bits, Object value, CallbackInfoReturnable<Integer> cir) {
        gluonRegisterIfNeeded();
    }

    @Inject(method = "getAndSet(IIILjava/lang/Object;)Ljava/lang/Object;", at = @At("HEAD"))
    private void gluon$onGetAndSet(int x, int y, int z, Object value, CallbackInfoReturnable<?> cir) {
        gluonEnsureDecompressed();
        gluonEnsureMutable();
    }

    @Inject(method = "getAndSetUnchecked(IIILjava/lang/Object;)Ljava/lang/Object;", at = @At("HEAD"))
    private void gluon$onGetAndSetUnchecked(int x, int y, int z, Object value, CallbackInfoReturnable<?> cir) {
        gluonEnsureDecompressed();
        gluonEnsureMutable();
    }

    @Inject(method = "set(IIILjava/lang/Object;)V", at = @At("HEAD"))
    private void gluon$onSet(int x, int y, int z, Object value, CallbackInfo ci) {
        gluonEnsureDecompressed();
        gluonEnsureMutable();
    }

    @Inject(method = "setUnchecked(IIILjava/lang/Object;)V", at = @At("HEAD"))
    private void gluon$onSetUnchecked(int x, int y, int z, Object value, CallbackInfo ci) {
        gluonEnsureDecompressed();
        gluonEnsureMutable();
    }

    @Inject(method = "fillUnchecked(IIIIIILjava/lang/Object;)V", at = @At("HEAD"))
    private void gluon$onFillUnchecked(int x0, int y0, int z0, int x1, int y1, int z1, Object value, CallbackInfo ci) {
        gluonEnsureDecompressed();
        gluonEnsureMutable();
    }

    @Inject(method = "getAll(Ljava/util/function/Consumer;)V", at = @At("HEAD"))
    private void gluon$onGetAll(CallbackInfo ci) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "read(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("HEAD"))
    private void gluon$onRead(CallbackInfo ci) {
        gluonEnsureDecompressed();
        gluonEnsureMutable();
    }

    @Inject(method = "read(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("RETURN"))
    private void gluon$afterRead(CallbackInfo ci) {
        gluonTryInternStorage();
        gluonRegisterIfNeeded();
    }

    @Inject(method = "write(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("HEAD"))
    private void gluon$onWrite(CallbackInfo ci) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "write(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("RETURN"))
    private void gluon$afterWrite(CallbackInfo ci) {
        gluonTryInternStorage();
    }

    @Inject(method = "pack(Lnet/minecraft/world/level/chunk/Strategy;)Lnet/minecraft/world/level/chunk/PalettedContainerRO$PackedData;", at = @At("HEAD"))
    private void gluon$onPack(CallbackInfoReturnable<?> cir) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "copy()Lnet/minecraft/world/level/chunk/PalettedContainer;", at = @At("HEAD"))
    private void gluon$onCopy(CallbackInfoReturnable<?> cir) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "count(Lnet/minecraft/world/level/chunk/PalettedContainer$CountConsumer;)V", at = @At("HEAD"))
    private void gluon$onCount(CallbackInfo ci) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "getSerializedSize()I", at = @At("HEAD"))
    private void gluon$onSerializedSize(CallbackInfoReturnable<Integer> cir) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "maybeHas(Ljava/util/function/Predicate;)Z", at = @At("HEAD"))
    private void gluon$onMaybeHas(CallbackInfoReturnable<Boolean> cir) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "forEachInPalette(Ljava/util/function/Consumer;)V", at = @At("HEAD"))
    private void gluon$onForEachInPalette(CallbackInfo ci) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "recreate()Lnet/minecraft/world/level/chunk/PalettedContainer;", at = @At("HEAD"))
    private void gluon$onRecreate(CallbackInfoReturnable<?> cir) {
        gluonEnsureDecompressed();
    }
}
