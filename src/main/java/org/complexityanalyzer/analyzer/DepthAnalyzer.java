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

package org.complexityanalyzer.analyzer;

import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceSet;
import net.minecraft.world.item.Item;
import org.complexityanalyzer.graph.IngredientSlot;
import org.complexityanalyzer.graph.RecipeGraph;
import org.complexityanalyzer.graph.RecipeNode;
import org.complexityanalyzer.resource.SourceManager;
import org.complexityanalyzer.resource.data.BaseResourceData;
import org.complexityanalyzer.util.Scope;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.ConcurrentHashMap;

public class DepthAnalyzer {
    private final RecipeGraph graph;
    private final ConcurrentHashMap<Item, Integer> cache;
    private final ConcurrentHashMap<Item, RecipeNode> recipeCache;
    private final SourceManager sourceManager;
    private final ThreadLocal<ReferenceSet<Item>> inProgress = ThreadLocal.withInitial(ReferenceOpenHashSet::new);
    private volatile ConcurrentHashMap<Item, RecipeNode> optimalRecipes;

    public DepthAnalyzer(RecipeGraph graph, SourceManager sourceManager) {
        this.graph = graph;
        this.cache = new ConcurrentHashMap<>();
        this.recipeCache = new ConcurrentHashMap<>();
        this.optimalRecipes = new ConcurrentHashMap<>();
        this.sourceManager = sourceManager;
    }

    public void setOptimalRecipes(Reference2ObjectMap<Item, RecipeNode> optimalRecipes) {
        this.optimalRecipes = new ConcurrentHashMap<>(optimalRecipes);
        this.recipeCache.clear();
        this.cache.clear();
    }

    public int getDepth(Item item) {
        var cachedDepth = cache.get(item);
        if (cachedDepth != null) return cachedDepth;
        return calculateDepth(item);
    }

    private int calculateDepth(Item item) {
        var cached = cache.get(item);
        if (cached != null) return cached;

        var visiting = inProgress.get();
        if (!visiting.add(item)) return 0;

        try (var ignored = Scope.of(() -> visiting.remove(item))) {
            int depth = computeDepth(item);
            cache.put(item, depth);
            return depth;
        }
    }

    private int computeDepth(Item item) {
        var recipe = getRecipeToFollow(item);
        if (recipe == null) return calculateSourceDepth(item);
        int maxDepth = 0;
        for (var slot : recipe.getIngredients()) maxDepth = Math.max(maxDepth, calculateSlotDepth(slot));
        return 1 + maxDepth;
    }

    private int calculateSourceDepth(Item item) {
        if (sourceManager == null) return 0;
        var source = sourceManager.analyze(item);
        if (source == null || source.getSourceItems().isEmpty()) return 0;

        int maxDepth = 0;
        boolean hasDeps = false;
        for (var entry : source.getSourceItems().reference2DoubleEntrySet()) {
            var dep = entry.getKey();
            if (dep == item) continue;
            maxDepth = Math.max(maxDepth, getDepth(dep));
            hasDeps = true;
        }
        return hasDeps ? 1 + maxDepth : 0;
    }

    private int calculateSlotDepth(IngredientSlot slot) {
        var variants = slot.getVariants();
        if (variants.isEmpty()) return 0;

        int minDepth = Integer.MAX_VALUE;
        for (var variant : variants) {
            int variantDepth = getDepth(variant.getItem());
            if (variantDepth < minDepth) minDepth = variantDepth;
        }

        return minDepth == Integer.MAX_VALUE ? 0 : minDepth;
    }

    @Nullable
    public RecipeNode getRecipeToFollow(Item item) {
        var cached = recipeCache.get(item);
        if (cached != null) return cached;

        var optimal = optimalRecipes.get(item);
        if (optimal != null) {
            recipeCache.put(item, optimal);
            return optimal;
        }

        if (hasFiniteBaseSource(item) || graph == null || !graph.hasRecipe(item)) return null;

        var bestFromGraph = graph.getBestRecipe(item);
        if (bestFromGraph == null || bestFromGraph.isBaseRecipe()) return null;

        recipeCache.put(item, bestFromGraph);
        return bestFromGraph;
    }

    private boolean hasFiniteBaseSource(Item item) {
        if (sourceManager == null) return false;
        var data = sourceManager.analyze(item);
        if (data == null || Double.isInfinite(data.getBaseFactor())) return false;
        return data.getSourceType() != BaseResourceData.ResourceSourceType.UNOBTAINABLE;
    }
}