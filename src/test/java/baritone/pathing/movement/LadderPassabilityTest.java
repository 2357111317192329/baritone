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

import baritone.pathing.precompute.Ternary;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.PathComputationType;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LadderPassabilityTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    public void ladderInBlocksToAvoidIsStillWalkThrough() {
        // fuyi-addon adds LADDER to blocksToAvoid at startup; the ladder must remain usable and
        // must not be treated as a block to mine when a movement enters its cell.
        BlockState ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.WEST);
        assertFalse(ladder.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
        assertTrue(ladder.isPathfindable(PathComputationType.LAND));
        assertTrue(MovementHelper.isClimbablePassableShape(ladder));
        assertEquals(Ternary.YES, MovementHelper.canWalkThroughBlockState(ladder, List.of(Blocks.LADDER)));
        assertEquals(Ternary.YES, MovementHelper.canWalkThroughBlockState(ladder, List.of()));
    }

    @Test
    public void vineInBlocksToAvoidIsStillWalkThrough() {
        BlockState vine = Blocks.VINE.defaultBlockState();
        assertTrue(MovementHelper.isClimbablePassableShape(vine));
        assertEquals(Ternary.YES, MovementHelper.canWalkThroughBlockState(vine, List.of(Blocks.VINE)));
    }

    @Test
    public void tripwireInBlocksToAvoidStaysAvoided() {
        BlockState tripwire = Blocks.TRIPWIRE.defaultBlockState();
        assertFalse(MovementHelper.isClimbablePassableShape(tripwire));
        assertEquals(Ternary.NO, MovementHelper.canWalkThroughBlockState(tripwire, List.of(Blocks.TRIPWIRE)));
    }

    @Test
    public void solidOrFenceInBlocksToAvoidStaysAvoided() {
        assertFalse(MovementHelper.isClimbablePassableShape(Blocks.STONE.defaultBlockState()));
        assertEquals(Ternary.NO, MovementHelper.canWalkThroughBlockState(Blocks.STONE.defaultBlockState(), List.of(Blocks.STONE)));
        assertFalse(MovementHelper.isClimbablePassableShape(Blocks.OAK_FENCE.defaultBlockState()));
        assertEquals(Ternary.NO, MovementHelper.canWalkThroughBlockState(Blocks.OAK_FENCE.defaultBlockState(), List.of(Blocks.OAK_FENCE)));
    }
}
