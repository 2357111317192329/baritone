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

package baritone.command.defaults;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.exception.CommandException;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.utils.BetterBlockPos;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

public class SurfaceCommand extends Command {

    protected SurfaceCommand(IBaritone baritone) {
        super(baritone, "surface", "top");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        final Level world = ctx.world();
        final BetterBlockPos playerPos = ctx.playerFeet();
        final int searchLimit = Mth.clamp(Baritone.settings().surfaceSearchYLimit.value, world.getMinY(), world.getMaxY() + 1);
        final int minY = Math.max(world.getMinY(), playerPos.y - 1);

        for (int y = searchLimit - 1; y >= minY; y--) {
            final BlockPos pos = new BlockPos(playerPos.x, y, playerPos.z);
            final BlockState state = world.getBlockState(pos);
            if (state.isAir()) {
                continue;
            }

            // A water surface is reached in the top water block itself.
            final BlockPos target = state.getCollisionShape(world, pos).isEmpty() ? pos : pos.above();
            if (target.getY() <= playerPos.y) {
                logDirect("Already at surface");
                return;
            }

            GoalBlock goal = new GoalBlock(target);
            logDirect(String.format("Going to: %s", goal));
            baritone.getCustomGoalProcess().setGoalAndPath(goal);
            return;
        }
        logDirect("No higher location found");
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) {
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Used to get out of caves, mines, ...";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Finds the highest non-air block in your column below surfaceSearchYLimit (default 140).",
                "Baritone paths above a block with collision, or into a block without collision such as water.",
                "",
                "Usage:",
                "> surface - Used to get out of caves, mines, ...",
                "> top - Used to get out of caves, mines, ..."
        );
    }
}
