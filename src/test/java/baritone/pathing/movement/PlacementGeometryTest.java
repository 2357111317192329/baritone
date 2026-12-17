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

package baritone.pathing.movement;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import baritone.pathing.precompute.Ternary;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PlacementGeometryTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /**
     * The real stall from the server log: standing on farmland puts the feet at 59.9375, so the crouching box
     * still dips 1/16 into the water cell next to us, and the server refuses the placement.
     */
    @Test
    public void farmlandFeetBlockTheNeighbouringCell() {
        AABB standingOnFarmland = new AABB(
                3681.613300053193, 59.9375, 683.0735677934411,
                3682.213300053193, 61.4375, 683.6735677934411);
        assertTrue(MovementHelper.boundingBoxIntersectsBlock(standingOnFarmland, new BlockPos(3682, 59, 683)));
        // The same player, centred in their own cell, is clear of it
        AABB centered = new AABB(
                3681.213300053193, 59.9375, 683.0735677934411,
                3681.813300053193, 61.4375, 683.6735677934411);
        assertFalse(MovementHelper.boundingBoxIntersectsBlock(centered, new BlockPos(3682, 59, 683)));
        // or stepped back out of the overhang
        assertFalse(MovementHelper.boundingBoxIntersectsBlock(standingOnFarmland.move(-0.4, 0, 0), new BlockPos(3682, 59, 683)));
    }

    @Test
    public void aOneDeepPuddleIsWadeable() {
        assertTrue(MovementHelper.isWadeablePuddle(Blocks.WATER.defaultBlockState(), Blocks.GRANITE.defaultBlockState()));
        assertTrue(MovementHelper.isWadeablePuddle(Blocks.WATER.defaultBlockState(), Blocks.DIRT.defaultBlockState()));
        assertTrue(MovementHelper.isWadeablePuddle(Blocks.WATER.defaultBlockState(), Blocks.FARMLAND.defaultBlockState()));
        assertTrue(MovementHelper.isWadeablePuddle(Blocks.WATER.defaultBlockState(), Blocks.DIRT_PATH.defaultBlockState()));
        assertTrue(MovementHelper.isWadeablePuddle(Blocks.WATER.defaultBlockState(), Blocks.SOUL_SAND.defaultBlockState()));
    }

    @Test
    public void aPuddleIsNotWadeableWithoutAFloorOrWithoutWater() {
        assertFalse(MovementHelper.isWadeablePuddle(Blocks.WATER.defaultBlockState(), Blocks.WATER.defaultBlockState()));
        assertFalse(MovementHelper.isWadeablePuddle(Blocks.WATER.defaultBlockState(), Blocks.AIR.defaultBlockState()));
        assertFalse(MovementHelper.isWadeablePuddle(Blocks.AIR.defaultBlockState(), Blocks.GRANITE.defaultBlockState()));
        assertFalse(MovementHelper.isWadeablePuddle(Blocks.LAVA.defaultBlockState(), Blocks.GRANITE.defaultBlockState()));
        assertFalse(MovementHelper.isWadeablePuddle(Blocks.WATER.defaultBlockState(), Blocks.OAK_FENCE.defaultBlockState()));
    }

    @Test
    public void netherPortalIsAValidWalkThroughDestination() {
        assertTrue(MovementHelper.canWalkThroughBlockState(Blocks.NETHER_PORTAL.defaultBlockState()) == Ternary.YES);
        assertTrue(MovementHelper.fullyPassableBlockState(Blocks.NETHER_PORTAL.defaultBlockState()) == Ternary.YES);
    }
}
