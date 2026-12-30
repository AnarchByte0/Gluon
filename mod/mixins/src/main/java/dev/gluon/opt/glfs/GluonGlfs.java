package dev.gluon.opt.glfs;

import com.mojang.serialization.DataResult;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;

/**
 * Decodes Rust GLFS v2 buffers (see {@code extract_glfs_v2} in {@code nbt.rs}):
 * block-state palettes + packed bit-storage are rebuilt directly, while biome
 * compounds are passed through as raw NBT and decoded by the registry-bound
 * vanilla biome codec. Everything is strictly validated; any failure returns
 * empty so the caller falls back to the vanilla path.
 */
public final class GluonGlfs {
    private static final int MAX_SECTIONS = 1024;
    private static final int MAX_PALETTE = 65536;
    private static final int MAX_DATA_LONGS = 8192;
    /** 4096 block entries × 15 bits (global palette) = 960 longs; headroom. */
    private static final int MAX_BLOCK_DATA_LONGS = 1024;

    /** Last decode failure reason (diagnostics; cleared on success). */
    public static volatile String lastDecodeError = null;

    private GluonGlfs() {
    }

    public record DecodedContainer(List<String> palette, long[] data) {
    }

    public record DecodedSection(int y, DecodedContainer states, byte[] biomeNbtPayload,
                                 byte[] blockLight, byte[] skyLight) {
    }

    public record DecodedChunk(List<DecodedSection> sections, CompoundTag restTag) {
    }

    private static <T> Optional<T> fail(String reason) {
        lastDecodeError = reason;
        dev.gluon.opt.stats.GluonStats.lastGlfsError = reason;
        return Optional.empty();
    }

    public static Optional<DecodedChunk> decode(byte[] glfs) {
        try {
            ByteBuffer buf = ByteBuffer.wrap(glfs).order(ByteOrder.LITTLE_ENDIAN);
            if (buf.remaining() < 6) {
                return fail("header_too_small");
            }
            int magic = buf.getInt();
            if (magic != 0x32464C47) { // "GLF2" little-endian
                return fail("bad_magic:" + Integer.toHexString(magic));
            }
            int sectionCount = buf.getShort() & 0xFFFF;
            if (sectionCount > MAX_SECTIONS) {
                return fail("section_count:" + sectionCount);
            }
            List<DecodedSection> sections = new ArrayList<>(sectionCount);
            for (int i = 0; i < sectionCount; i++) {
                int y = buf.get();
                int flags = buf.get() & 0xFF;
                DecodedContainer states = (flags & 0x01) != 0 ? readContainer(buf) : null;
                byte[] biomePayload = (flags & 0x02) != 0 ? readBytes(buf) : null;
                byte[] blockLight = (flags & 0x04) != 0 ? readBytes(buf) : null;
                byte[] skyLight = (flags & 0x08) != 0 ? readBytes(buf) : null;
                if ((flags & 0x01) != 0 && (states == null || !validateStates(states))) {
                    return fail("invalid_states:y=" + y);
                }
                if (biomePayload != null && biomePayload.length < 1) {
                    return fail("empty_biome_payload:y=" + y);
                }
                if (blockLight != null && blockLight.length != DataLayer.SIZE) {
                    return fail("bad_block_light:y=" + y);
                }
                if (skyLight != null && skyLight.length != DataLayer.SIZE) {
                    return fail("bad_sky_light:y=" + y);
                }
                sections.add(new DecodedSection(y, states, biomePayload, blockLight, skyLight));
            }
            int restLen = buf.getInt();
            if (restLen < 0 || restLen != buf.remaining()) {
                return fail("rest_len:" + restLen + "/rem=" + buf.remaining());
            }
            byte[] restBytes = new byte[restLen];
            buf.get(restBytes);
            CompoundTag restTag = NbtIo.read(
                    new DataInputStream(new ByteArrayInputStream(restBytes)),
                    NbtAccounter.unlimitedHeap());
            if (restTag == null) {
                return fail("rest_tag_null");
            }
            lastDecodeError = null;
            dev.gluon.opt.stats.GluonStats.lastGlfsError = null;
            return Optional.of(new DecodedChunk(sections, restTag));
        } catch (RuntimeException | java.io.IOException e) {
            lastDecodeError = e.getClass().getSimpleName() + ": " + e.getMessage();
            dev.gluon.opt.stats.GluonStats.lastGlfsError = lastDecodeError;
            return Optional.empty();
        }
    }

    private static DecodedContainer readContainer(ByteBuffer buf) {
        int paletteLen = buf.getInt();
        if (paletteLen <= 0 || paletteLen > MAX_PALETTE) {
            throw new IllegalArgumentException("palette size out of range: " + paletteLen);
        }
        List<String> palette = new ArrayList<>(paletteLen);
        for (int i = 0; i < paletteLen; i++) {
            int len = buf.getShort() & 0xFFFF;
            byte[] bytes = new byte[len];
            buf.get(bytes);
            palette.add(new String(bytes, StandardCharsets.UTF_8));
        }
        int hasData = buf.get() & 0xFF;
        long[] data = null;
        if (hasData == 1) {
            int longs = buf.getInt();
            if (longs < 0 || longs > MAX_DATA_LONGS) {
                throw new IllegalArgumentException("data longs out of range: " + longs);
            }
            data = new long[longs];
            for (int i = 0; i < longs; i++) {
                data[i] = buf.getLong();
            }
        } else if (hasData != 0) {
            throw new IllegalArgumentException("bad has_data flag: " + hasData);
        }
        if (palette.size() == 1 && data != null) {
            throw new IllegalArgumentException("single-entry palette with data");
        }
        if (palette.size() > 1 && data == null) {
            throw new IllegalArgumentException("multi-entry palette without data");
        }
        if (data != null && data.length > MAX_BLOCK_DATA_LONGS) {
            throw new IllegalArgumentException("implausible block data length: " + data.length);
        }
        return new DecodedContainer(palette, data);
    }

    private static byte[] readBytes(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0 || len > buf.remaining()) {
            throw new IllegalArgumentException("byte field length out of range: " + len);
        }
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return bytes;
    }

    private static boolean validateStates(DecodedContainer container) {
        for (String entry : container.palette()) {
            if (resolveBlockState(entry) == null) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static BlockState resolveBlockState(String entry) {
        int bracket = entry.indexOf('[');
        String name = bracket < 0 ? entry : entry.substring(0, bracket);
        Identifier id = Identifier.tryParse(name);
        if (id == null) {
            return null;
        }
        Block block = BuiltInRegistries.BLOCK.getValue(id);
        if (block == null) {
            return null;
        }
        BlockState state = block.defaultBlockState();
        if (bracket >= 0) {
            if (!entry.endsWith("]")) {
                return null;
            }
            String props = entry.substring(bracket + 1, entry.length() - 1);
            for (String pair : props.split(",")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    return null;
                }
                String key = pair.substring(0, eq);
                String value = pair.substring(eq + 1);
                Property<?> property = null;
                for (Property<?> p : state.getProperties()) {
                    if (p.getName().equals(key)) {
                        property = p;
                        break;
                    }
                }
                if (property == null) {
                    return null;
                }
                Optional<?> resolved = property.getValue(value);
                if (resolved.isEmpty()) {
                    return null;
                }
                state = applyPropertyValue(state, property, resolved.get());
            }
        }
        return state;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockState applyPropertyValue(BlockState state, Property property, Object value) {
        return state.setValue(property, (Comparable) value);
    }

    /** Rebuilds the block-state container from decoded palette + packed longs. */
    public static Optional<PalettedContainer<BlockState>> buildBlockStates(
            PalettedContainerFactory factory, DecodedContainer container) {
        return buildBlockStates(factory.blockStatesStrategy(), container);
    }

    /** Strategy-level variant (usable without a biome registry). */
    public static Optional<PalettedContainer<BlockState>> buildBlockStates(
            net.minecraft.world.level.chunk.Strategy<BlockState> strategy,
            DecodedContainer container) {
        try {
            List<BlockState> palette = new ArrayList<>(container.palette().size());
            for (String entry : container.palette()) {
                BlockState resolved = resolveBlockState(entry);
                if (resolved == null) {
                    return fail("block_state_unresolved:" + entry);
                }
                palette.add(resolved);
            }
            DataResult<PalettedContainer<BlockState>> unpacked = PalettedContainer.unpack(
                    strategy,
                    new PalettedContainerRO.PackedData<>(palette, storageOf(container.data())));
            if (unpacked.result().isEmpty()) {
                return fail("block_unpack:" + unpacked.error().map(Object::toString).orElse("empty"));
            }
            return unpacked.result();
        } catch (RuntimeException e) {
            return fail("block_unpack_ex:" + e);
        }
    }

    /** Decodes the raw biome compound with the factory's registry-bound codec. */
    @SuppressWarnings("unchecked")
    public static Optional<PalettedContainerRO<Holder<Biome>>> buildBiomes(
            PalettedContainerFactory factory, byte[] payload) {
        if (payload == null || payload.length == 0) {
            return Optional.of(factory.createForBiomes());
        }
        try {
            // Wrap the bare compound payload as a named root compound:
            // TAG_Compound(10), root name length 0, then the payload itself.
            byte[] root = new byte[3 + payload.length];
            root[0] = 10;
            root[1] = 0;
            root[2] = 0;
            System.arraycopy(payload, 0, root, 3, payload.length);
            CompoundTag tag = NbtIo.read(
                    new DataInputStream(new ByteArrayInputStream(root)),
                    NbtAccounter.unlimitedHeap());
            if (tag == null) {
                return fail("biome_tag_null");
            }
            DataResult<PalettedContainerRO<Holder<Biome>>> result =
                    (DataResult<PalettedContainerRO<Holder<Biome>>>)
                            (DataResult<?>) factory.biomeContainerCodec().parse(NbtOps.INSTANCE, tag);
            if (result.result().isEmpty()) {
                return fail("biome_parse:" + result.error().map(Object::toString).orElse("empty"));
            }
            return result.result();
        } catch (Throwable t) {
            return fail("biome_ex:" + t);
        }
    }

    /** Builds vanilla section data from decoded sections; empty on any failure. */
    public static Optional<List<SerializableChunkData.SectionData>> buildSectionData(
            PalettedContainerFactory factory, List<DecodedSection> sections) {
        try {
            List<SerializableChunkData.SectionData> out = new ArrayList<>(sections.size());
            for (DecodedSection section : sections) {
                PalettedContainer<BlockState> states;
                if (section.states() == null) {
                    states = factory.createForBlockStates();
                } else {
                    Optional<PalettedContainer<BlockState>> built =
                            buildBlockStates(factory, section.states());
                    if (built.isEmpty()) {
                        return Optional.empty();
                    }
                    states = built.get();
                }

                Optional<PalettedContainerRO<Holder<Biome>>> biomes =
                        buildBiomes(factory, section.biomeNbtPayload());
                if (biomes.isEmpty()) {
                    return Optional.empty();
                }

                LevelChunkSection chunkSection = new LevelChunkSection(states, biomes.get());
                DataLayer blockLight = section.blockLight() == null ? null : new DataLayer(section.blockLight());
                DataLayer skyLight = section.skyLight() == null ? null : new DataLayer(section.skyLight());
                out.add(new SerializableChunkData.SectionData(
                        section.y(), chunkSection, blockLight, skyLight));
            }
            return Optional.of(out);
        } catch (RuntimeException e) {
            return fail("build_sections_ex:" + e);
        }
    }

    private static Optional<LongStream> storageOf(long[] data) {
        return data == null ? Optional.empty() : Optional.of(LongStream.of(data));
    }
}
