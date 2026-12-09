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
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.cache;

import baritone.Baritone;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.cache.ICachedWorld;
import baritone.api.cache.IWorldData;
import baritone.api.utils.Helper;
import com.google.common.cache.CacheBuilder;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * @author Brady
 * @since 8/4/2018
 */
public final class CachedWorld implements ICachedWorld, Helper {

    /**
     * The maximum number of regions in any direction from (0,0)
     */
    private static final int REGION_MAX = 30_000_000 / 512 + 1;

    private static final ScheduledThreadPoolExecutor AUTOSAVE = new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("Baritone Cache Autosave").factory());

    static {
        AUTOSAVE.setRemoveOnCancelPolicy(true);
    }

    /**
     * A map of all of the cached regions.
     */
    private Long2ObjectMap<CachedRegion> cachedRegions = new Long2ObjectOpenHashMap<>();

    /**
     * Held while a region is read from disk, so two threads don't load the same one. Not the lock on this.
     */
    private final Object diskLock = new Object();

    /**
     * Regions with a background load already on the way, see tryLoadFromDiskAsync
     */
    private final LongSet pendingLoads = LongSets.synchronize(new LongOpenHashSet());

    /**
     * The directory that the cached region files are saved to
     */
    private final String directory;
    private final Settings settings;

    /**
     * Queue of positions to pack. Refers to the toPackMap, in that every element of this queue will be a
     * key in that map.
     */
    private final SequencedSet<ChunkPos> toPackQueue = new LinkedHashSet<>();

    /**
     * All chunk positions pending packing. This map will be updated in-place if a new update to the chunk occurs
     * while waiting in the queue for the packer thread to get to it.
     */
    private final Map<ChunkPos, LevelChunk> toPackMap = CacheBuilder.newBuilder().softValues().<ChunkPos, LevelChunk>build().asMap();

    // Guards the queue and its worker, and the lifetime of the autosave task.
    private final Object workerLock = new Object();
    private int openWorlds;
    private ScheduledFuture<?> autosave;
    private boolean packing;
    private boolean saveAfterPacking;

    private final DimensionType dimension;

    private final ResourceKey<Level> dimensionId;

    CachedWorld(Path directory, DimensionType dimension, ResourceKey<Level> dimensionId, Settings settings) {
        if (!Files.exists(directory)) {
            try {
                Files.createDirectories(directory);
            } catch (IOException ignored) {
            }
        }
        this.directory = directory.toString();
        this.dimension = dimension;
        this.dimensionId = dimensionId;
        this.settings = settings;
        System.out.println("Cached world directory: " + directory);
    }

    void open() {
        synchronized (workerLock) {
            if (openWorlds++ == 0) {
                autosave = AUTOSAVE.scheduleWithFixedDelay(this::save, 30, 600, TimeUnit.SECONDS);
            }
        }
    }

    void close() {
        synchronized (workerLock) {
            if (openWorlds == 0 || --openWorlds != 0) {
                return;
            }
            autosave.cancel(false);
            autosave = null;
            // Flush after the last queued chunk is packed, without waiting on the game thread.
            saveAfterPacking = true;
            startPacker();
        }
    }

    @Override
    public final void queueForPacking(LevelChunk chunk) {
        synchronized (workerLock) {
            if (openWorlds == 0) {
                return;
            }
            toPackMap.put(chunk.getPos(), chunk);
            toPackQueue.add(chunk.getPos());
            startPacker();
        }
    }

    private void startPacker() {
        if (!packing) {
            packing = true;
            Baritone.getExecutor().execute(this::packQueuedChunks);
        }
    }

    @Override
    public final boolean isCached(int blockX, int blockZ) {
        CachedRegion region = getRegion(blockX >> 9, blockZ >> 9);
        if (region == null) {
            return false;
        }
        return region.isCached(blockX & 511, blockZ & 511);
    }

    public final boolean regionLoaded(int blockX, int blockZ) {
        return getRegion(blockX >> 9, blockZ >> 9) != null;
    }

    @Override
    public final ArrayList<BlockPos> getLocationsOf(String block, int maximum, int centerX, int centerZ, int maxRegionDistanceSq) {
        ArrayList<BlockPos> res = new ArrayList<>();
        int centerRegionX = centerX >> 9;
        int centerRegionZ = centerZ >> 9;

        int searchRadius = 0;
        while (searchRadius <= maxRegionDistanceSq) {
            for (int xoff = -searchRadius; xoff <= searchRadius; xoff++) {
                for (int zoff = -searchRadius; zoff <= searchRadius; zoff++) {
                    int distance = xoff * xoff + zoff * zoff;
                    if (distance != searchRadius) {
                        continue;
                    }
                    int regionX = xoff + centerRegionX;
                    int regionZ = zoff + centerRegionZ;
                    CachedRegion region = getOrCreateRegion(regionX, regionZ);
                    if (region != null) {
                        // TODO: 100% verify if this or addAll is faster.
                        res.addAll(region.getLocationsOf(block));
                    }
                }
            }
            if (res.size() >= maximum) {
                return res;
            }
            searchRadius++;
        }
        return res;
    }

    private void updateCachedChunk(CachedChunk chunk) {
        final int regionX = chunk.x >> 5;
        final int regionZ = chunk.z >> 5;
        while (true) {
            CachedRegion region = getOrCreateRegion(regionX, regionZ);
            synchronized (region) {
                if (getRegion(regionX, regionZ) == region) {
                    region.updateCachedChunk(chunk.x & 31, chunk.z & 31, chunk);
                    return;
                }
            }
        }
    }

    @Override
    public final void save() {
        final long expirySeconds = this.settings.cachedChunksExpirySeconds.value;
        if (!this.settings.chunkCaching.value) {
            System.out.println("Not saving to disk; chunk caching is disabled.");
            allRegions().forEach(region -> {
                if (region != null) {
                    region.removeExpired(expirySeconds);
                }
            }); // even if we aren't saving to disk, still delete expired old chunks from RAM
            prune();
            return;
        }
        long start = System.nanoTime() / 1000000L;
        allRegions().parallelStream().forEach(region -> {
            if (region != null) {
                region.save(this.directory, expirySeconds);
            }
        });
        long now = System.nanoTime() / 1000000L;
        System.out.println("World save took " + (now - start) + "ms");
        prune();
    }

    /**
     * Delete regions that are too far from the player
     */
    private void prune() {
        if (!this.settings.pruneRegionsFromRAM.value) {
            return;
        }
        BlockPos pruneCenter = guessPosition();
        for (CachedRegion region : allRegions()) {
            if (region == null) {
                continue;
            }
            // doubles, not ints: past ~46k blocks away distX * distX overflowed, so far away regions could stay in ram forever
            double distX = ((region.getX() << 9) + 256) - pruneCenter.getX();
            double distZ = ((region.getZ() << 9) + 256) - pruneCenter.getZ();
            double dist = Math.sqrt(distX * distX + distZ * distZ);
            if (dist > 1024) {
                synchronized (region) {
                    // An autosave can overlap packing. Keep updates that happened after the save.
                    if (this.settings.chunkCaching.value && region.hasUnsavedChanges()) {
                        continue;
                    }
                    synchronized (this) {
                        cachedRegions.remove(getRegionID(region.getX(), region.getZ()), region);
                    }
                }
            }
        }
    }

    /**
     * If we are still in this world and dimension, return player feet, otherwise return most recently modified chunk
     */
    private BlockPos guessPosition() {
        for (IBaritone ibaritone : BaritoneAPI.getProvider().getAllBaritones()) {
            IWorldData data = ibaritone.getWorldProvider().getCurrentWorld();
            if (data != null && data.getCachedWorld() == this && ibaritone.getPlayerContext().player() != null) {
                return ibaritone.getPlayerContext().playerFeet();
            }
        }
        CachedChunk mostRecentlyModified = null;
        for (CachedRegion region : allRegions()) {
            if (region == null) {
                continue;
            }
            CachedChunk ch = region.mostRecentlyModified();
            if (ch == null) {
                continue;
            }
            if (mostRecentlyModified == null || mostRecentlyModified.cacheTimestamp < ch.cacheTimestamp) {
                mostRecentlyModified = ch;
            }
        }
        if (mostRecentlyModified == null) {
            return new BlockPos(0, 0, 0);
        }
        return new BlockPos((mostRecentlyModified.x << 4) + 8, 0, (mostRecentlyModified.z << 4) + 8);
    }

    private synchronized List<CachedRegion> allRegions() {
        return new ArrayList<>(this.cachedRegions.values());
    }

    @Override
    public final void reloadAllFromDisk() {
        long start = System.nanoTime() / 1000000L;
        final long expirySeconds = this.settings.cachedChunksExpirySeconds.value;
        allRegions().forEach(region -> {
            if (region != null) {
                region.load(this.directory, expirySeconds);
            }
        });
        long now = System.nanoTime() / 1000000L;
        System.out.println("World load took " + (now - start) + "ms");
    }

    @Override
    public final synchronized CachedRegion getRegion(int regionX, int regionZ) {
        return cachedRegions.get(getRegionID(regionX, regionZ));
    }

    /**
     * Returns the region at the specified region coordinates. If a
     * region is not found, then a new one is created.
     *
     * @param regionX The region X coordinate
     * @param regionZ The region Z coordinate
     * @return The region located at the specified coordinates
     */
    private CachedRegion getOrCreateRegion(int regionX, int regionZ) {
        CachedRegion region = getRegion(regionX, regionZ);
        if (region != null) {
            return region;
        }
        // this used to load the file while holding the lock on the whole world, so the pathing thread asking
        // isLoaded / getRegion for any region at all sat there until the gzip was done. same for the main thread
        // in ExploreProcess. now the disk gets its own lock and the world lock is only held for the put
        synchronized (diskLock) {
            region = getRegion(regionX, regionZ); // somebody else could have loaded it while we waited
            if (region != null) {
                return region;
            }
            CachedRegion newRegion = new CachedRegion(regionX, regionZ, dimension, dimensionId);
            newRegion.load(this.directory, this.settings.cachedChunksExpirySeconds.value);
            synchronized (this) {
                cachedRegions.put(getRegionID(regionX, regionZ), newRegion);
            }
            return newRegion;
        }
    }

    public void tryLoadFromDisk(int regionX, int regionZ) {
        getOrCreateRegion(regionX, regionZ);
    }

    // ExploreProcess asks about every chunk it's considering every tick, and each one in a region that isn't loaded
    // yet used to get its own executor task (and its own thread, the executor doesn't queue). one per region is plenty
    public void tryLoadFromDiskAsync(int regionX, int regionZ) {
        long id = getRegionID(regionX, regionZ);
        if (!pendingLoads.add(id)) {
            return;
        }
        Baritone.getExecutor().execute(() -> {
            try {
                getOrCreateRegion(regionX, regionZ);
            } finally {
                pendingLoads.remove(id);
            }
        });
    }

    /**
     * Returns the region ID based on the region coordinates. 0 will be
     * returned if the specified region coordinates are out of bounds.
     *
     * @param regionX The region X coordinate
     * @param regionZ The region Z coordinate
     * @return The region ID
     */
    private long getRegionID(int regionX, int regionZ) {
        if (!isRegionInWorld(regionX, regionZ)) {
            return 0;
        }

        return (long) regionX & 0xFFFFFFFFL | ((long) regionZ & 0xFFFFFFFFL) << 32;
    }

    /**
     * Returns whether or not the specified region coordinates is within the world bounds.
     *
     * @param regionX The region X coordinate
     * @param regionZ The region Z coordinate
     * @return Whether or not the region is in world bounds
     */
    private boolean isRegionInWorld(int regionX, int regionZ) {
        return regionX <= REGION_MAX && regionX >= -REGION_MAX && regionZ <= REGION_MAX && regionZ >= -REGION_MAX;
    }

    private void packQueuedChunks() {
        while (true) {
            ChunkPos pos;
            LevelChunk chunk = null;
            synchronized (workerLock) {
                pos = toPackQueue.isEmpty() ? null : toPackQueue.removeFirst();
                if (pos == null) {
                    if (!saveAfterPacking) {
                        packing = false;
                        return;
                    }
                    saveAfterPacking = false;
                } else {
                    // A soft value may have been collected while it was waiting in the queue.
                    chunk = toPackMap.remove(pos);
                    if (toPackQueue.size() > this.settings.chunkPackerQueueMaxSize.value) {
                        continue;
                    }
                }
            }
            try {
                if (pos == null) {
                    save();
                } else if (chunk != null) {
                    updateCachedChunk(ChunkPacker.pack(chunk));
                }
            } catch (Throwable th) {
                // One bad chunk must not leave later chunks stranded in the queue.
                th.printStackTrace();
            }
        }
    }
}
