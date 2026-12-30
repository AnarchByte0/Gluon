package dev.gluon.opt.mixin.glfs;

import net.minecraft.nbt.CompoundTag;

import java.util.IdentityHashMap;
import java.util.List;

/**
 * Hand-off of decoded GLFS sections from the storage read thread to the
 * {@code SerializableChunkData.parse} thread (chunks flow through
 * {@code CompletableFuture}s in 26.4.1, so a ThreadLocal would not survive).
 * Keyed by tag identity; entries are removed on consumption. When full, new
 * chunks simply use the vanilla path instead of stashing (existing entries
 * are never dropped, so a rest-tag is never left without its sections).
 */
public final class GluonGlfsStash {
    private static final int MAX_PENDING = 512;

    public record Pending(List<GluonGlfs.DecodedSection> sections, byte[] rawNbt) {
    }

    private static final IdentityHashMap<CompoundTag, Pending> PENDING = new IdentityHashMap<>();

    private GluonGlfsStash() {
    }

    public static boolean put(CompoundTag tag, List<GluonGlfs.DecodedSection> sections, byte[] rawNbt) {
        synchronized (PENDING) {
            if (PENDING.size() >= MAX_PENDING) {
                return false;
            }
            PENDING.put(tag, new Pending(sections, rawNbt));
            return true;
        }
    }

    public static Pending take(CompoundTag tag) {
        synchronized (PENDING) {
            return PENDING.remove(tag);
        }
    }

    public static void clear() {
        synchronized (PENDING) {
            PENDING.clear();
        }
    }
}
