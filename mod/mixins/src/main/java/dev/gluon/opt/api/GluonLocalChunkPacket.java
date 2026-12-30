package dev.gluon.opt.api;

import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Duck interface attached to {@code ClientboundLevelChunkPacketData} to bypass
 * {@code FriendlyByteBuf} serialization/deserialization in pure singleplayer.
 */
public interface GluonLocalChunkPacket {
    LevelChunkSection[] gluonLocalSections();
}
