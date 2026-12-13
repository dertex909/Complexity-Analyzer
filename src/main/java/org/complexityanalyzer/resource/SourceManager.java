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

package org.complexityanalyzer.resource;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import org.complexityanalyzer.ComplexityAnalyzer;
import org.complexityanalyzer.core.AnalysisEngine;
import org.complexityanalyzer.resource.data.BaseResourceData;
import org.complexityanalyzer.util.ComplexityComparators;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.complexityanalyzer.util.LogMarkers.RESOURCE_SOURCE_MANAGER;

@ApiStatus.Internal
public class SourceManager {
    private static final Object NULL_SENTINEL = new Object();
    private final ObjectList<IResourceSource> sources;
    private final ConcurrentHashMap<Item, Object> cache = new ConcurrentHashMap<>();

    public SourceManager(ObjectList<IResourceSource> initialSources) {
        var sorted = new ObjectArrayList<>(initialSources);
        sorted.sort(ComplexityComparators.RESOURCE_SOURCE_BY_PRIORITY_DESCENDING);
        this.sources = ObjectLists.unmodifiable(sorted);
    }

    public void initialize(Level level) {
        var successCount = new AtomicInteger(0);
        var failCount = new AtomicInteger(0);
        var sourceSnapshot = this.sources;

        if (!(level instanceof ServerLevel serverLevel) || serverLevel.getServer().isSameThread()) {
            ComplexityAnalyzer.LOGGER.info(RESOURCE_SOURCE_MANAGER, "Initializing {} resource sources sequentially...", sources.size());
            for (var source : sourceSnapshot) initOne(source, level, successCount, failCount);
            ComplexityAnalyzer.LOGGER.info(RESOURCE_SOURCE_MANAGER, "Resource sources initialized: {} success, {} failed", successCount.get(), failCount.get());
            return;
        }

        var server = serverLevel.getServer();
        ComplexityAnalyzer.LOGGER.info(RESOURCE_SOURCE_MANAGER, "Initializing {} resource sources concurrently...", sources.size());

        var serverFutures = new ObjectArrayList<Future<?>>();
        var offThreadSources = new ObjectArrayList<IResourceSource>();
        for (var source : sourceSnapshot) {
            if (source.requiresServerThread()) {
                serverFutures.add(server.submit(() -> initOne(source, level, successCount, failCount)));
            } else {
                offThreadSources.add(source);
            }
        }

        for (var source : offThreadSources) initOne(source, level, successCount, failCount);

        for (var f : serverFutures) {
            try {
                f.get();
            } catch (Exception e) {
                ComplexityAnalyzer.LOGGER.error(RESOURCE_SOURCE_MANAGER, "Server-thread source init failed", e);
            }
        }

        ComplexityAnalyzer.LOGGER.info(RESOURCE_SOURCE_MANAGER, "Resource sources initialized: {} success, {} failed", successCount.get(), failCount.get());
    }

    private void initOne(IResourceSource source, Level level, AtomicInteger successCount, AtomicInteger failCount) {
        try {
            long start = System.currentTimeMillis();
            source.initialize(level);
            successCount.incrementAndGet();
            ComplexityAnalyzer.LOGGER.info(RESOURCE_SOURCE_MANAGER, "Initialized resource source: {} in {}ms", source.getName(), System.currentTimeMillis() - start);
        } catch (Exception e) {
            failCount.incrementAndGet();
            ComplexityAnalyzer.LOGGER.error(RESOURCE_SOURCE_MANAGER, "Failed to initialize source: {}", source.getName(), e);
        }
    }

    public double getBaseFactor(Item item) {
        var data = analyze(item);
        return data != null ? data.getBaseFactor() : -1.0;
    }

    @Nullable
    public BaseResourceData analyze(Item item) {
        var cached = cache.computeIfAbsent(item, k -> {
            var res = performAnalysis(k);
            return res != null ? res : NULL_SENTINEL;
        });
        return cached == NULL_SENTINEL ? null : (BaseResourceData) cached;
    }

    @Nullable
    private BaseResourceData performAnalysis(Item item) {
        BaseResourceData bestData = null;
        var bestFactor = Double.POSITIVE_INFINITY;
        for (var source : sources) {
            if (!source.canProvide(item)) continue;
            var data = source.analyze(item);
            if (data == null) continue;
            var factor = data.getBaseFactor();
            if (bestData != null && !(factor < bestFactor)) continue;
            bestFactor = factor;
            bestData = data;
        }
        if (bestData == null) return null;
        var usable = !Double.isInfinite(bestFactor) && bestData.getSourceType() != BaseResourceData.ResourceSourceType.UNOBTAINABLE;
        if (usable) return bestData;
        var engine = AnalysisEngine.getInstance();
        if (engine == null) return bestData;
        var graph = engine.getGraph();
        if (graph == null || !graph.hasRecipe(item)) return bestData;
        for (var recipe : graph.getRecipes(item)) if (!recipe.isBaseRecipe()) return null;
        return bestData;
    }

    public ObjectList<BaseResourceData> findAllSources(Item item) {
        var results = new ObjectArrayList<BaseResourceData>();

        for (var source : sources) {
            if (!source.canProvide(item)) continue;
            if (source instanceof IMultiSourceProvider multiSource) {
                results.addAll(multiSource.findAllSources(item));
                continue;
            }
            var data = source.analyze(item);
            if (data != null) results.add(data);
        }

        return results;
    }

    public ObjectList<IResourceSource> getSources() {
        return this.sources;
    }

    @Nullable
    public <T extends IResourceSource> T getSourceByType(Class<T> type) {
        for (var source : sources) if (type.isInstance(source)) return type.cast(source);
        return null;
    }
}