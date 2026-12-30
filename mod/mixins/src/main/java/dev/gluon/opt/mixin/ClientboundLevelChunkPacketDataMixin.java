package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.api.GluonLocalChunkPacket;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * In pure singleplayer (integrated server, not published to LAN), avoids allocating
 * and filling the ~60 KB {@code byte[]} chunk payload buffer. Instead, holds a
 * snapshot of {@link LevelChunkSection} references (whose backing arrays are CoW-shared
 * via {@code GluonBitStorageDedup}) and lazily serializes only if a wire buffer is
 * actually requested (e.g., LAN opens or a mod encodes the packet).
 */
@Mixin(ClientboundLevelChunkPacketData.class)
public abstract class ClientboundLevelChunkPacketDataMixin implements GluonLocalChunkPacket {
    @Shadow
    @Final
    @Mutable
    private byte[] buffer;

    @Shadow
    private static int calculateChunkSize(LevelChunk chunk) {
        throw new AssertionError();
    }

    @Shadow
    private ByteBuf getWriteBuffer() {
        throw new AssertionError();
    }

    @Shadow
    public static void extractChunkData(FriendlyByteBuf buf, LevelChunk chunk) {
        throw new AssertionError();
    }

    @Unique
    private LevelChunkSection[] gluonLocalSections = null;

    @Unique
    private static boolean gluonIsPureSingleplayer(LevelChunk chunk) {
        if (!GluonRuntime.get().config().singleplayerZeroCopyEnabled || chunk == null) {
            return false;
        }
        var level = chunk.getLevel();
        if (level == null) {
            return false;
        }
        MinecraftServer srv = level.getServer();
        return srv != null && srv.isSingleplayer() && !srv.isPublished();
    }

    @Redirect(
            method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;calculateChunkSize(Lnet/minecraft/world/level/chunk/LevelChunk;)I"
            )
    )
    private int gluon$skipAllocInSingleplayer(LevelChunk chunk) {
        if (gluonIsPureSingleplayer(chunk)) {
            LevelChunkSection[] src = chunk.getSections();
            LevelChunkSection[] copy = new LevelChunkSection[src.length];
            for (int i = 0; i < src.length; i++) {
                copy[i] = src[i].copy();
            }
            this.gluonLocalSections = copy;
            return 0;
        }
        return calculateChunkSize(chunk);
    }

    @Redirect(
            method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;extractChunkData(Lnet/minecraft/network/FriendlyByteBuf;Lnet/minecraft/world/level/chunk/LevelChunk;)V"
            )
    )
    private void gluon$skipExtractInSingleplayer(FriendlyByteBuf buf, LevelChunk chunk) {
        if (this.gluonLocalSections != null) {
            return;
        }
        extractChunkData(buf, chunk);
    }

    @Unique
    private synchronized void gluonEnsureSerialized() {
        LevelChunkSection[] local = this.gluonLocalSections;
        if (local == null || this.buffer.length != 0) {
            return;
        }
        int size = 0;
        for (LevelChunkSection s : local) {
            size += s.getSerializedSize();
        }
        this.buffer = new byte[size];
        FriendlyByteBuf buf = new FriendlyByteBuf(this.getWriteBuffer());
        for (LevelChunkSection s : local) {
            s.write(buf);
        }
    }

    @Inject(method = "getReadBuffer()Lnet/minecraft/network/FriendlyByteBuf;", at = @At("HEAD"))
    private void gluon$beforeGetReadBuffer(CallbackInfoReturnable<FriendlyByteBuf> cir) {
        gluonEnsureSerialized();
    }

    @Inject(
            method = "lambda$static$2(Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)[B",
            at = @At("HEAD")
    )
    private static void gluon$beforeCodecBufferRead(
            ClientboundLevelChunkPacketData data,
            CallbackInfoReturnable<byte[]> cir
    ) {
        if (data != null) {
            ((ClientboundLevelChunkPacketDataMixin) (Object) data).gluonEnsureSerialized();
        }
    }

    @Override
    public LevelChunkSection[] gluonLocalSections() {
        return this.gluonLocalSections;
    }
}
