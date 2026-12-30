package dev.gluon.opt.mixin.glfs;

import com.mojang.serialization.DataResult;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;

/**
 * Decodes Rust GLFS v2 buffers (see {@code extract_glfs_v2} in {@code nbt.rs}):
 * paletted sections in binary form plus the rest-of-chunk compound with an
 * emptied {@code sections} list. Everything is strictly validated here
 * (registry resolution, data-length sanity); any doubt returns empty so the
 * caller falls back to the vanilla path.
 */
public final class GluonGlfs {
    private static final int MAX_SECTIONS = 1024;
    private static final int MAX_PALETTE = 65536;
    private static final int MAX_DATA_LONGS = 8192;

    private GluonGlfs() {
    }

    public record DecodedContainer(List<String> palette, long[] data) {
    }

    public record DecodedSection(int y, DecodedContainer states, DecodedContainer biomes,
                                 byte[] blockLight, byte[] skyLight) {
    }

    public record DecodedChunk(List<DecodedSection> sections, CompoundTag restTag) {
    }

    public static Optional<DecodedChunk> decode(byte[] glfs) {
        try {
            ByteBuffer buf = ByteBuffer.wrap(glfs).order(ByteOrder.LITTLE_ENDIAN);
            if (buf.remaining() < 6) {
                return Optional.empty();
            }
            int magic = buf.getInt();
            if (magic != 0x32464C47) { // "GLF2" little-endian
                return Optional.empty();
            }
            int sectionCount = buf.getShort() & 0xFFFF;
            if (sectionCount > MAX_SECTIONS) {
                return Optional.empty();
            }
            List<DecodedSection> sections = new ArrayList<>(sectionCount);
            for (int i = 0; i < sectionCount; i++) {
                int y = buf.get();
                int flags = buf.get() & 0xFF;
                DecodedContainer states = (flags & 0x01) != 0 ? readContainer(buf, true) : null;
                DecodedContainer biomes = (flags & 0x02) != 0 ? readContainer(buf, false) : null;
                byte[] blockLight = (flags & 0x04) != 0 ? readBytes(buf) : null;
                byte[] skyLight = (flags & 0x08) != 0 ? readBytes(buf) : null;
                if ((flags & 0x01) != 0 && (states == null || !validateStates(states))) {
                    return Optional.empty();
                }
                if ((flags & 0x02) != 0 && (biomes == null || !validateBiomes(biomes))) {
                    return Optional.empty();
                }
                if (blockLight != null && blockLight.length != DataLayer.SIZE) {
                    return Optional.empty();
                }
                if (skyLight != null && skyLight.length != DataLayer.SIZE) {
                    return Optional.empty();
                }
                sections.add(new DecodedSection(y, states, biomes, blockLight, skyLight));
            }
            int restLen = buf.getInt();
            if (restLen < 0 || restLen != buf.remaining()) {
                return Optional.empty();
            }
            byte[] restBytes = new byte[restLen];
            buf.get(restBytes);
            CompoundTag restTag = NbtIo.read(new DataInputStream(new ByteArrayInputStream(restBytes)), NbtAccounter.unlimitedHeap());
            if (restTag == null) {
                return Optional.empty();
            }
            return Optional.of(new DecodedChunk(sections, restTag));
        } catch (RuntimeException | java.io.IOException e) {
            return Optional.empty();
        }
    }

    private static DecodedContainer readContainer(ByteBuffer buf, boolean blocks) {
        int paletteLen = buf.getInt();
        if (paletteLen <= 0 || paletteLen > MAX_PALETTE) {
            throw new IllegalArgumentException("palette size out of range: " + paletteLen);
        }
        List<String> palette = new ArrayList<>(paletteLen);
        for (int i = 0; i < paletteLen; i++) {
            int len = buf.getShort() & 0xFFFF;
            byte[] bytes = new byte[len];
            buf.get(bytes);
            palette.add(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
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
        if (blocks && data != null) {
            int n = data.length;
            if (n != 256 && n != 320 && n != 384 && n != 448 && n != 512) {
                throw new IllegalArgumentException("implausible block data length: " + n);
            }
        }
        if (!blocks && data != null && (data.length < 1 || data.length > 64)) {
            throw new IllegalArgumentException("implausible biome data length: " + data.length);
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

    private static boolean validateBiomes(DecodedContainer container) {
        // Syntax-only here (no level registry access on the storage thread);
        // holders are resolved at build time in parse(), with vanilla reparse
        // as the fallback if resolution fails there.
        for (String entry : container.palette()) {
            if (Identifier.tryParse(entry) == null) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Optional<Holder.Reference<net.minecraft.world.level.biome.Biome>> resolveBiomeHolder(Identifier id) {
        try {
            net.minecraft.core.Registry rawRegistry = BuiltInRegistries.REGISTRY;
            net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> registry =
                    (net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome>)
                            rawRegistry.getValue(net.minecraft.core.registries.Registries.BIOME);
            if (registry == null) {
                return Optional.empty();
            }
            return registry.get(net.minecraft.resources.ResourceKey.create(
                    net.minecraft.core.registries.Registries.BIOME, id));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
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
                    List<BlockState> palette = new ArrayList<>(section.states().palette().size());
                    for (String entry : section.states().palette()) {
                        BlockState resolved = resolveBlockState(entry);
                        if (resolved == null) {
                            return Optional.empty();
                        }
                        palette.add(resolved);
                    }
                    DataResult<PalettedContainer<BlockState>> unpacked = PalettedContainer.unpack(
                            factory.blockStatesStrategy(),
                            new PalettedContainerRO.PackedData<>(palette, storageOf(section.states().data())));
                    if (unpacked.error().isPresent() || unpacked.result().isEmpty()) {
                        return Optional.empty();
                    }
                    states = unpacked.result().get();
                }

                PalettedContainerRO<Holder<net.minecraft.world.level.biome.Biome>> biomes;
                if (section.biomes() == null) {
                    biomes = factory.createForBiomes();
                } else {
                    List<Holder<net.minecraft.world.level.biome.Biome>> palette =
                            new ArrayList<>(section.biomes().palette().size());
                    for (String entry : section.biomes().palette()) {
                        Identifier id = Identifier.tryParse(entry);
                        if (id == null) {
                            return Optional.empty();
                        }
                        Optional<Holder.Reference<net.minecraft.world.level.biome.Biome>> holder =
                                resolveBiomeHolder(id);
                        if (holder.isEmpty()) {
                            return Optional.empty();
                        }
                        palette.add(holder.get());
                    }
                    DataResult<PalettedContainer<Holder<net.minecraft.world.level.biome.Biome>>> unpacked = PalettedContainer.unpack(
                            factory.biomeStrategy(),
                            new PalettedContainerRO.PackedData<>(palette, storageOf(section.biomes().data())));
                    if (unpacked.error().isPresent() || unpacked.result().isEmpty()) {
                        return Optional.empty();
                    }
                    biomes = unpacked.result().get();
                }

                LevelChunkSection chunkSection = new LevelChunkSection(states, biomes);
                DataLayer blockLight = section.blockLight() == null ? null : new DataLayer(section.blockLight());
                DataLayer skyLight = section.skyLight() == null ? null : new DataLayer(section.skyLight());
                out.add(new SerializableChunkData.SectionData(section.y(), chunkSection, blockLight, skyLight));
            }
            return Optional.of(out);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Optional<LongStream> storageOf(long[] data) {
        return data == null ? Optional.empty() : Optional.of(LongStream.of(data));
    }
}
