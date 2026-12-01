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

package org.complexityanalyzer.command;

import org.complexityanalyzer.command.util.Com;

public final class ComplexityCommand {
    private static final String BASE = "complexity";
    public static final String ROOT = "/" + BASE;

    private ComplexityCommand() {
    }

    public static Com register() {
        return Com.lit(BASE)
                .then(SystemCommand.register())
                .then(Com.lit("analyze")
                        .then(AnalyzeCommand.register())
                        .then(EntityAnalyzeCommand.register())
                        .then(LootAnalyzeCommand.register()))
                .then(ExportCommand.register())
                .then(WebCommand.register())
                .then(ResourceCommand.register())
                .then(GeoScanCommands.register());
    }
}