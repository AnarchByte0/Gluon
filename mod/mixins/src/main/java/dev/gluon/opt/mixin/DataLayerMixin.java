package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.nativeapi.GluonNative;
import dev.gluon.opt.section.GluonLightDedup;
import dev.gluon.opt.section.GluonSectionSweeper;
import net.minecraft.world.level.chunk.DataLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Optional;

/**
 * Offloads idle vanilla {@link DataLayer} 2048-byte light nibble arrays
 * into Gluon's Rust off-heap LZ4 store and transparently decompresses on access.
 *
 * Uses strict exact-class checks ({@code getClass() == DataLayer.class}) so
 * custom mod subclasses keep their own storage untouched.
 */
@Mixin(DataLayer.class)
public abstract class DataLayerMixin implements GluonSectionSweeper.CompressibleSection {
    @Shadow
    protected byte[] data;

    @Shadow
    private int defaultValue;

    @Unique
    private volatile long gluonHandle = 0L;
    @Unique
    private volatile boolean gluonCowShared = false;
    @Unique
    private volatile boolean gluonRegistered = false;
    @Unique
    private volatile long gluonLastAccessMs = System.currentTimeMillis();

    @Unique
    private void gluonRegisterIfNeeded() {
        // Off-heap light swap is unsafe on client: mesher may observe null data
        // / race with compression. Keep enabled for dedicated server only.
        if (GluonRuntime.isClientSide()) {
            return;
        }
        if (!this.gluonRegistered
                && (Object) this.getClass() == DataLayer.class
                && this.data != null
                && GluonRuntime.get().config().lightOffheapEnabled) {
            this.gluonRegistered = true;
            GluonRuntime.get().sweeper().register(this);
        }
    }

    @Inject(method = "<init>([B)V", at = @At("RETURN"))
    private void gluon$compactOrIntern(byte[] bytes, CallbackInfo ci) {
        if ((Object) this.getClass() != DataLayer.class) {
            return;
        }
        byte[] d = this.data;
        if (d == null || d.length != DataLayer.SIZE) {
            return;
        }
        byte first = d[0];
        int lo = first & 0x0F;
        if (lo == ((first & 0xFF) >>> 4)) {
            boolean allSame = true;
            for (int i = 1; i < DataLayer.SIZE; i++) {
                if (d[i] != first) {
                    allSame = false;
                    break;
                }
            }
            if (allSame) {
                this.defaultValue = lo;
                this.data = null;
                this.gluonCowShared = false;
                GluonLightDedup.recordHomogenousCompacted();
                return;
            }
        }
        if (GluonRuntime.get().config().cowDedupEnabled) {
            this.data = GluonLightDedup.intern(d);
            this.gluonCowShared = true;
        }
        gluonRegisterIfNeeded();
    }

    @Unique
    private void gluonEnsureMutable() {
        if (!this.gluonCowShared) {
            return;
        }
        synchronized (this) {
            if (!this.gluonCowShared) {
                return;
            }
            if (this.data != null) {
                this.data = this.data.clone();
            }
            this.gluonCowShared = false;
        }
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
                byte[] raw = bytesOpt.get();
                if (raw.length != DataLayer.SIZE) {
                    this.gluonHandle = 0L;
                    api.freeSection(handle);
                    runtime.stats().recordSectionFallback();
                    return;
                }
                this.data = raw;
                this.gluonCowShared = false;
                runtime.sweeper().untrackCompressed(handle);
                api.freeSection(handle);
                this.gluonHandle = 0L;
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

    @Override
    public int gluonEstimateRawBytes() {
        if ((Object) this.getClass() != DataLayer.class
                || !GluonRuntime.get().config().lightOffheapEnabled
                || this.gluonHandle != 0L) {
            return 0;
        }
        byte[] d = this.data;
        return (d != null && d.length == DataLayer.SIZE) ? DataLayer.SIZE : 0;
    }

    @Override
    public int gluonCopyRawTo(MemorySegment dst, long offset, int maxBytes) {
        if ((Object) this.getClass() != DataLayer.class
                || !GluonRuntime.get().config().lightOffheapEnabled
                || maxBytes < DataLayer.SIZE) {
            return 0;
        }
        synchronized (this) {
            if (this.gluonHandle != 0L || this.data == null || this.data.length != DataLayer.SIZE) {
                return 0;
            }
            MemorySegment.copy(this.data, 0, dst, ValueLayout.JAVA_BYTE, offset, DataLayer.SIZE);
            return DataLayer.SIZE;
        }
    }

    @Override
    public void gluonMarkCompressed(long handle, long expectedAccessMs) {
        if (handle == 0L) {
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
            if (this.gluonHandle != 0L
                    || this.gluonLastAccessMs != expectedAccessMs
                    || this.data == null
                    || this.data.length != DataLayer.SIZE) {
                if (api != null) {
                    api.freeSection(handle);
                }
                return;
            }
            this.data = null;
            this.gluonHandle = handle;
            this.gluonRegistered = false;
        }
    }

    @Inject(method = "get(I)I", at = @At("HEAD"))
    private void gluon$onGet(int index, CallbackInfoReturnable<Integer> cir) {
        gluonEnsureDecompressed();
    }

    @Inject(method = "getData()[B", at = @At("HEAD"))
    private void gluon$onGetData(CallbackInfoReturnable<byte[]> cir) {
        gluonEnsureDecompressed();
        gluonEnsureMutable();
    }

    @Inject(method = "getData()[B", at = @At("RETURN"))
    private void gluon$afterGetData(CallbackInfoReturnable<byte[]> cir) {
        gluonRegisterIfNeeded();
    }

    @Inject(method = "copy()Lnet/minecraft/world/level/chunk/DataLayer;", at = @At("HEAD"), cancellable = true)
    private void gluon$onCopy(CallbackInfoReturnable<DataLayer> cir) {
        gluonEnsureDecompressed();
        if ((Object) this.getClass() == DataLayer.class
                && this.gluonHandle == 0L
                && this.data != null
                && this.gluonCowShared
                && GluonRuntime.get().config().cowDedupEnabled) {
            cir.setReturnValue(new DataLayer(this.data));
        }
    }

    @Inject(method = "fill(I)V", at = @At("HEAD"))
    private void gluon$onFill(int value, CallbackInfo ci) {
        this.gluonLastAccessMs = System.currentTimeMillis();
        this.gluonCowShared = false;
        if (this.gluonHandle == 0L) {
            return;
        }
        synchronized (this) {
            long handle = this.gluonHandle;
            if (handle != 0L) {
                GluonRuntime runtime = GluonRuntime.get();
                runtime.sweeper().untrackCompressed(handle);
                GluonNative api = runtime.nativeApi();
                if (api != null) {
                    api.freeSection(handle);
                }
                this.gluonHandle = 0L;
                this.gluonRegistered = false;
            }
        }
    }

    @Inject(method = "isDefinitelyHomogenous()Z", at = @At("HEAD"), cancellable = true)
    private void gluon$onIsDefinitelyHomogenous(CallbackInfoReturnable<Boolean> cir) {
        if (this.gluonHandle != 0L) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "isDefinitelyFilledWith(I)Z", at = @At("HEAD"), cancellable = true)
    private void gluon$onIsDefinitelyFilledWith(int value, CallbackInfoReturnable<Boolean> cir) {
        if (this.gluonHandle != 0L) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "isEmpty()Z", at = @At("HEAD"), cancellable = true)
    private void gluon$onIsEmpty(CallbackInfoReturnable<Boolean> cir) {
        if (this.gluonHandle != 0L) {
            cir.setReturnValue(false);
        }
    }
}
