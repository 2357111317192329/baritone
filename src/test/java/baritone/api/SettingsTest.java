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

package baritone.api;

import baritone.api.utils.SettingsUtil;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SettingsTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    public void mineOreBlocksDefaultsToOresAndCanBeOverridden() throws Exception {
        Settings settings = new Settings();
        assertTrue(settings.mineOreBlocks.value.contains(Blocks.DIAMOND_ORE));
        assertTrue(settings.mineOreBlocks.value.contains(Blocks.DEEPSLATE_DIAMOND_ORE));
        assertTrue(settings.mineOreBlocks.value.contains(Blocks.ANCIENT_DEBRIS));
        assertFalse(settings.mineOreBlocks.value.contains(Blocks.STONE));
        assertFalse(settings.mineOreBlocks.value.contains(Blocks.NETHERRACK));

        String serialized = SettingsUtil.settingValueToString(settings.mineOreBlocks);
        assertEquals("coal_ore,deepslate_coal_ore,iron_ore,deepslate_iron_ore,"
                        + "copper_ore,deepslate_copper_ore,gold_ore,deepslate_gold_ore,"
                        + "redstone_ore,deepslate_redstone_ore,emerald_ore,"
                        + "deepslate_emerald_ore,lapis_ore,deepslate_lapis_ore,"
                        + "diamond_ore,deepslate_diamond_ore,nether_gold_ore,"
                        + "nether_quartz_ore,ancient_debris",
                serialized);

        SettingsUtil.parseAndApply(settings, "mineoreblocks", "minecraft:stone,minecraft:diamond_ore");
        assertEquals(List.of(Blocks.STONE, Blocks.DIAMOND_ORE), new ArrayList<>(settings.mineOreBlocks.value));
    }
}
