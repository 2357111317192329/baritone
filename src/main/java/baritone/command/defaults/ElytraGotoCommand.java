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

import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.datatypes.RelativeGoalBlock;
import baritone.api.command.datatypes.RelativeGoalXZ;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.utils.BetterBlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;

import java.util.List;
import java.util.stream.Stream;

public final class ElytraGotoCommand extends Command {

    private final ElytraCommand elytraCommand;

    ElytraGotoCommand(IBaritone baritone, ElytraCommand elytraCommand) {
        super(baritone, "elytragoto");
        this.elytraCommand = elytraCommand;
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMin(2);
        args.requireMax(3);
        if (ctx.player() == null || ctx.world() == null) {
            throw new CommandInvalidStateException("No player is loaded");
        }
        BetterBlockPos origin = ctx.playerFeet();
        Goal goal = args.hasExactly(2)
                ? withCruiseAltitude(args.getDatatypePost(RelativeGoalXZ.INSTANCE, origin), origin.y)
                : args.getDatatypePost(RelativeGoalBlock.INSTANCE, origin);
        elytraCommand.start(goal);
        logDirect("Elytra destination: " + goal);
    }

    private Goal withCruiseAltitude(GoalXZ goal, int playerY) {
        final Level world = ctx.world();
        if (world.dimension() == Level.NETHER) {
            // The Elytra process already selects the cave or roof according to the player's position.
            return goal;
        }
        final int minY = world.getMinY();
        final int maxY = minY + Math.min(world.getHeight(), 384) - 1;
        final int cruiseY = world.dimension() == Level.END ? Mth.clamp(playerY, 40, 120) : playerY;
        return new GoalBlock(goal.getX(), Mth.clamp(cruiseY, minY, maxY), goal.getZ());
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) {
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Fly to coordinates with an elytra";
    }

    @Override
    public List<String> getLongDesc() {
        return List.of(
                "Start elytra flight to the given coordinates. Relative coordinates use the same syntax as #goto.",
                "When Y is omitted, the elytra process chooses an altitude for the current dimension.",
                "",
                "Usage:",
                "> elytragoto <x> <z>",
                "> elytragoto <x> <y> <z>"
        );
    }
}
