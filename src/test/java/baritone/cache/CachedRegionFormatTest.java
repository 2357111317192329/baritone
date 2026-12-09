/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <http://www.gnu.org/licenses/>.
 */

package baritone.cache;

import baritone.api.Settings;
import baritone.api.utils.BlockUtils;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.assertEquals;

public class CachedRegionFormatTest {
    private static final int LEGACY_WRAPPED_COUNT = 65_536;
    private static DimensionType dimension;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        dimension = VanillaRegistries.createLookup().lookupOrThrow(Registries.DIMENSION_TYPE)
                .getOrThrow(BuiltinDimensionTypes.OVERWORLD).value();
    }

    @Test
    public void ordinaryCountsKeepTheOldFormatAndIndexBuriedBlocksBelowZero() throws Exception {
        final Path directory = folder.getRoot().toPath();
        final BlockPos chest = new BlockPos(3, -52, 4);
        final CachedRegion region = region(0);
        region.updateCachedChunk(0, 0, chunk(0, List.of(chest)));
        // Test the index both before serialization and after loading the file.
        assertEquals(Blocks.CHEST, region.getBlock(chest.getX(), chest.getY(), chest.getZ()).getBlock());
        region.save(directory.toString(), -1);
        assertEquals(CachedRegion.CACHED_REGION_MAGIC, magic(directory.resolve("r.0.0.bcr")));
        final CachedRegion loaded = region(0);
        loaded.load(directory.toString(), -1);
        assertEquals(List.of(chest), loaded.getLocationsOf(BlockUtils.blockToString(Blocks.CHEST)));
        assertEquals(Blocks.CHEST, loaded.getBlock(chest.getX(), chest.getY(), chest.getZ()).getBlock());
    }

    @Test
    public void wideCountsRoundTripWithoutTruncation() throws Exception {
        final Path directory = folder.getRoot().toPath();
        final List<BlockPos> chests = new ArrayList<>(LEGACY_WRAPPED_COUNT + 1);
        for (int i = 0; i <= LEGACY_WRAPPED_COUNT; i++) {
            chests.add(chestPosition(i));
        }
        final CachedRegion region = region(0);
        region.updateCachedChunk(0, 0, chunk(0, chests));
        region.save(directory.toString(), -1);
        assertEquals(456022912, magic(directory.resolve("r.0.0.bcr")));

        final CachedRegion loaded = region(0);
        loaded.load(directory.toString(), -1);
        assertEquals(chests, loaded.getLocationsOf(BlockUtils.blockToString(Blocks.CHEST)));
    }

    @Test
    public void legacyZeroCountReads65536LocationsWithoutConsumingTheNextEntry() throws Exception {
        final Path directory = folder.getRoot().toPath();
        final String chest = BlockUtils.blockToString(Blocks.CHEST);
        final String barrier = BlockUtils.blockToString(Blocks.BARRIER);
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(directory.resolve("r.0.0.bcr"))))) {
            out.writeInt(CachedRegion.CACHED_REGION_MAGIC);
            out.writeByte(1);
            out.write(new byte[CachedChunk.sizeInBytes(CachedChunk.size(dimension.height()))]);
            out.write(new byte[32 * 32 - 1]);
            for (int i = 0; i < 256; i++) {
                out.writeUTF("minecraft:air");
            }
            out.writeShort(2);
            out.writeUTF(chest);
            out.writeShort(0);
            for (int i = 0; i < LEGACY_WRAPPED_COUNT; i++) {
                out.writeByte(i & 255);
                out.writeInt(i >>> 8);
            }
            out.writeUTF(barrier);
            out.writeShort(1);
            out.writeByte(0);
            out.writeInt(256);
            out.writeLong(System.currentTimeMillis());
        }
        final CachedRegion loaded = region(0);
        loaded.load(directory.toString(), -1);
        final List<BlockPos> chests = loaded.getLocationsOf(chest);
        assertEquals(LEGACY_WRAPPED_COUNT, chests.size());
        assertEquals(chestPosition(0), chests.getFirst());
        assertEquals(chestPosition(LEGACY_WRAPPED_COUNT - 1), chests.getLast());
        assertEquals(List.of(chestPosition(LEGACY_WRAPPED_COUNT)), loaded.getLocationsOf(barrier));
    }

    @Test
    public void closingFlushesTheCacheAgainAfterReopeningTheSameWorld() throws Exception {
        final Path directory = folder.getRoot().toPath();
        // Construct settings without starting the Baritone provider, which requires a Minecraft client.
        final Constructor<Settings> constructor = Settings.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        final Settings settings = constructor.newInstance();
        settings.pruneRegionsFromRAM.value = false;
        final CachedWorld world = new CachedWorld(directory, dimension, Level.OVERWORLD, settings);
        try (WatchService watch = directory.getFileSystem().newWatchService()) {
            directory.register(watch, StandardWatchEventKinds.ENTRY_CREATE);
            for (int regionX = 0; regionX < 2; regionX++) {
                world.open();
                try {
                    world.tryLoadFromDisk(regionX, 0);
                    world.getRegion(regionX, 0).updateCachedChunk(0, 0, chunk(regionX * 32, List.of(chestPosition(1))));
                } finally {
                    world.close();
                }
                final Path saved = directory.resolve("r." + regionX + ".0.bcr");
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Files.isRegularFile(saved)) {
                    WatchKey change = watch.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                    if (change == null) {
                        break;
                    }
                    change.pollEvents();
                    change.reset();
                }
                final CachedRegion loaded = region(regionX);
                loaded.load(directory.toString(), -1);
                assertEquals(List.of(chestPosition(1).offset(regionX * 512, 0, 0)),
                        loaded.getLocationsOf(BlockUtils.blockToString(Blocks.CHEST)));
            }
        }
    }

    private static CachedRegion region(int x) {
        return new CachedRegion(x, 0, dimension, Level.OVERWORLD);
    }

    private static BlockPos chestPosition(int index) {
        return new BlockPos(index & 15, dimension.minY() + (index >>> 8), (index >>> 4) & 15);
    }

    private static CachedChunk chunk(int chunkX, List<BlockPos> chests) {
        final BitSet bits = new BitSet(CachedChunk.size(dimension.height()));
        for (BlockPos pos : chests) {
            final int index = CachedChunk.getPositionIndex(pos.getX(), pos.getY() - dimension.minY(), pos.getZ());
            bits.set(index, index + 2);
            final int above = CachedChunk.getPositionIndex(pos.getX(), dimension.height() - 1, pos.getZ());
            bits.set(above, above + 2);
        }
        final BlockState[] overview = new BlockState[256];
        Arrays.fill(overview, Blocks.STONE.defaultBlockState());
        return new CachedChunk(chunkX, 0, dimension.height(), dimension.minY(), bits, overview,
                Map.of(BlockUtils.blockToString(Blocks.CHEST), chests), System.currentTimeMillis());
    }

    private static int magic(Path file) throws Exception {
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(Files.newInputStream(file)))) {
            return in.readInt();
        }
    }
}
