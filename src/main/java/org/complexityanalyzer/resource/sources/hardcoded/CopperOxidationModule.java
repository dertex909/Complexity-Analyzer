/*
 * Complexity Analyzer
 * Copyright (C) 2025-2026 dertex909
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package org.complexityanalyzer.resource.sources.hardcoded;

import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.WeatheringCopper;
import org.complexityanalyzer.api.IHardcodedSourceRegistry;
import org.complexityanalyzer.core.GameRegistryManager;
import org.complexityanalyzer.resource.data.BaseResourceData;
import org.jetbrains.annotations.ApiStatus;

import static net.minecraft.world.item.Items.AIR;

@ApiStatus.Internal
public final class CopperOxidationModule {

    private CopperOxidationModule() {
    }

    public static void register(Level ignored, IHardcodedSourceRegistry registry) {
        for (var block : GameRegistryManager.getAllBlocks()) {
            var nextBlock = WeatheringCopper.getNext(block).orElse(null);
            if (nextBlock == null) continue;

            var inputItem = block.asItem();
            var resultItem = nextBlock.asItem();
            if (inputItem == AIR || resultItem == AIR || inputItem == resultItem) continue;

            var data = new BaseResourceData.Builder(resultItem)
                    .sourceType(BaseResourceData.ResourceSourceType.BLOCK_TRANSFORMATION)
                    .baseFactor(1.0)
                    .addSourceItem(inputItem, 1.0)
                    .details("Copper oxidation over time")
                    .build();

            registry.register(resultItem, data);
        }
    }
}