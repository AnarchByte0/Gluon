package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.api.GluonLocalChunkPacket;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Receives zero-copy {@link LevelChunkSection} snapshots in pure singleplayer
 * without triggering {@code FriendlyByteBuf} serialization or deserialization.
 */
@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin {
    @Redirect(
            method = "replaceWithPacketData(IILnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;getReadBuffer()Lnet/minecraft/network/FriendlyByteBuf;"
            )
    )
    private FriendlyByteBuf gluon$tryZeroCopyReceive(ClientboundLevelChunkPacketData data) {
        if (data instanceof GluonLocalChunkPacket localPacket) {
            LevelChunkSection[] local = localPacket.gluonLocalSections();
            LevelChunkSection[] target = ((ChunkAccess) (Object) this).getSections();
            if (local != null && target != null && local.length == target.length) {
                for (int i = 0; i < local.length; i++) {
                    target[i] = local[i].copy();
                }
                GluonRuntime.get().stats().recordLocalZeroCopy();
                return null;
            }
        }
        return data.getReadBuffer();
    }

    @Redirect(
            method = "replaceWithPacketData(IILnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;read(Lnet/minecraft/network/FriendlyByteBuf;)V"
            )
    )
    private void gluon$skipReadIfZeroCopy(LevelChunkSection section, FriendlyByteBuf buf) {
        if (buf == null) {
            return;
        }
        section.read(buf);
    }
}
