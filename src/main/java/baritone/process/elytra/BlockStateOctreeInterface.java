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

package baritone.process.elytra;

import baritone.process.elytra.pathfinder.Chunk;
import baritone.process.elytra.pathfinder.NetherPathfinder;

/**
 * @author Brady
 */
public final class BlockStateOctreeInterface {

    private final NetherPathfinder pathfinder;
    private final int minY;

    // The game thread and the solver can both hold the read lock. Publish the coordinates and
    // chunk together so one reader cannot see a chunk that belongs to the other's coordinates.
    private volatile CachedLookup lastLookup;

    private record CachedLookup(int x, int z, Chunk chunk) {}

    public BlockStateOctreeInterface(final NetherPathfinderContext context) {
        this.pathfinder = context.context;
        this.minY = context.minY;
    }

    void clear() {
        this.lastLookup = null;
    }

    public boolean get0(final int x, final int y, final int z) {
        final int adjustedY = y - this.minY;
        if (adjustedY < 0 || adjustedY > 383) {
            return false;
        }
        final int chunkX = x >> 4;
        final int chunkZ = z >> 4;
        final CachedLookup last = this.lastLookup;
        if (last != null && last.x() == chunkX && last.z() == chunkZ) {
            return last.chunk().isSolid(x & 15, adjustedY, z & 15);
        }
        final Chunk chunk = this.pathfinder.getChunkOrDefault(chunkX, chunkZ, true);
        // A concurrent path search can load a previously missing chunk from the disk cache.
        if (chunk != Chunk.SOLID) {
            this.lastLookup = new CachedLookup(chunkX, chunkZ, chunk);
        }
        return chunk.isSolid(x & 15, adjustedY, z & 15);
    }
}
