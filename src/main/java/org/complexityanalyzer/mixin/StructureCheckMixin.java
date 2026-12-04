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

package org.complexityanalyzer.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Map;

/**
 * Temporary workaround for concurrent access to vanilla StructureCheck
 * during asynchronous structure lookups.
 * <p>
 * Remove after the upstream issue is fixed and the fix is verified:
 * <a href="https://github.com/Jarva/Ars-Additions/issues/61">link</a>
 */
@Mixin(StructureCheck.class)
public abstract class StructureCheckMixin {
    @WrapMethod(method = "checkStart")
    private StructureCheckResult complexity$synchronizeCheckStart(ChunkPos chunkPos, Structure structure, StructurePlacement placement,
                                                                  boolean skipReferenced, Operation<StructureCheckResult> original) {
        synchronized (this) {
            return original.call(chunkPos, structure, placement, skipReferenced);
        }
    }

    @WrapMethod(method = "onStructureLoad")
    private void complexity$synchronizeOnStructureLoad(ChunkPos chunkPos, Map<Structure, StructureStart> structureStarts, Operation<Void> original) {
        synchronized (this) {
            original.call(chunkPos, structureStarts);
        }
    }

    @WrapMethod(method = "incrementReference")
    private void complexity$synchronizeIncrementReference(ChunkPos chunkPos, Structure structure, Operation<Void> original) {
        synchronized (this) {
            original.call(chunkPos, structure);
        }
    }
}