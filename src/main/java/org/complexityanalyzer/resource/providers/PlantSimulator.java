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

package org.complexityanalyzer.resource.providers;

import com.mojang.authlib.GameProfile;
import it.unimi.dsi.fastutil.objects.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import org.complexityanalyzer.ComplexityAnalyzer;
import org.complexityanalyzer.core.GameRegistryManager;
import org.complexityanalyzer.util.ProbeScope;
import org.complexityanalyzer.util.Scope;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;
import java.util.UUID;

import static org.complexityanalyzer.util.LogMarkers.PLANT_SIMULATOR;

@ApiStatus.Internal
public class PlantSimulator {

    private static final GroundResult NO_GROUND = new GroundResult(Blocks.AIR, Direction.DOWN);
    private static final String AGE_PROPERTY_NAME = BlockStateProperties.AGE_1.getName();
    private static final IntegerProperty NO_AGE = IntegerProperty.create("ca_no_age", 0, 1);
    private static final SimulationResult EMPTY_SIMULATION = new SimulationResult(Reference2DoubleMaps.emptyMap(), 0);
    private static final GameProfile PLANT_SIM_PROFILE = new GameProfile(new UUID(0L, 1L), "[PlantSim]");
    private static final BlockPos SIM_ORIGIN = new BlockPos(20_000_000, 200, 20_000_000);

    private static final int BARRIER_RADIUS = 16;
    private static final int SEARCH_RADIUS = 32;
    private static final int DEPTH_BELOW = 30;
    private static final int HEIGHT_ABOVE = 30;
    private static final int MAX_TICKS = 50;
    private static final int MAX_BONEMEAL = 8;
    private static final int FLAG_NO_UPDATE = 2 | 16;

    private static final ObjectList<Block> PRIORITY_GROUNDS = ObjectArrayList.of(
            Blocks.FARMLAND, Blocks.PODZOL, Blocks.MYCELIUM, Blocks.DIRT,
            Blocks.GRASS_BLOCK, Blocks.SAND, Blocks.RED_SAND, Blocks.GRAVEL,
            Blocks.NETHERRACK, Blocks.SOUL_SAND, Blocks.SOUL_SOIL, Blocks.END_STONE, Blocks.WATER
    );

    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

    private final Reference2ObjectMap<Block, SimulationResult> cache = new Reference2ObjectOpenHashMap<>();
    private final Reference2ObjectMap<Block, IntegerProperty> agePropCache = new Reference2ObjectOpenHashMap<>();
    private final Reference2IntMap<Block> ageMaxCache = new Reference2IntOpenHashMap<>();
    private final Reference2ObjectMap<Block, GroundResult> groundCache = new Reference2ObjectOpenHashMap<>();

    private final int simOriginX = SIM_ORIGIN.getX();
    private final int simOriginY = SIM_ORIGIN.getY();
    private final int simOriginZ = SIM_ORIGIN.getZ();
    private final int originChunkX = simOriginX >> 4;
    private final int originChunkZ = simOriginZ >> 4;

    private Player fakePlayer;
    private boolean platformReady = false;

    public Object2ObjectMap<Block, SimulationResult> simulateAll(ObjectList<Block> blocks, ServerLevel level) {
        if (blocks == null || blocks.isEmpty()) return null;

        try (var ignored = ProbeScope.open()) {
            clearCaches();
            ensurePlatform(level);
            fakePlayer = FakePlayerFactory.get(level, PLANT_SIM_PROFILE);
            var results = new Object2ObjectOpenHashMap<Block, SimulationResult>();

            for (var block : blocks) {
                try {
                    var result = simulate(block, level);
                    if (result != null) results.put(block, result);
                } catch (Throwable t) {
                    ComplexityAnalyzer.LOGGER.warn(PLANT_SIMULATOR, "Skipping {} due to error: {}", GameRegistryManager.getBlockId(block), t.toString());
                }
            }

            collectAndClear(level, null, null, 0L, true);
            clearEntitiesInsideBox(level);
            releasePlatform(level);
            fakePlayer = null;
            return results.isEmpty() ? null : results;
        }
    }

    public void clearCaches() {
        cache.clear();
        groundCache.clear();
        ageMaxCache.clear();
        agePropCache.clear();
    }

    public boolean isPlant(Block block) {
        if (block == null || block == Blocks.AIR) return false;
        try {
            var state = block.defaultBlockState();
            if (state.isAir() || state.is(BlockTags.FLOWERS)) return false;
            if (state.is(BlockTags.CROPS) || state.is(BlockTags.SAPLINGS)) return true;
            if (block == Blocks.FIRE || block == Blocks.SNOW || block == Blocks.TURTLE_EGG) return false;

            var hardness = state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (hardness < 0.0f || hardness > 0.5f) return false;

            var hasGrowth = block instanceof BonemealableBlock || state.isRandomlyTicking() || findAgeProperty(block) != null;
            if (!hasGrowth) return false;

            return !state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean hasTallGrowth(ServerLevel level, BlockPos plantPos) {
        int py = plantPos.getY() + 3;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                mutablePos.set(plantPos.getX() + dx, py, plantPos.getZ() + dz);
                if (!level.getBlockState(mutablePos).isAir()) return true;
            }
        }
        return false;
    }

    private void clearEntitiesInsideBox(ServerLevel level) {
        var interiorBox = new AABB(simOriginX - BARRIER_RADIUS, simOriginY - DEPTH_BELOW,
                simOriginZ - BARRIER_RADIUS, simOriginX + BARRIER_RADIUS,
                simOriginY + HEIGHT_ABOVE, simOriginZ + BARRIER_RADIUS);

        for (var entity : level.getEntities(null, interiorBox)) if (entity instanceof ItemEntity) entity.discard();
    }

    private SimulationResult runSimulation(Block plantBlock, ServerLevel level) {
        var drops = new Reference2DoubleOpenHashMap<Item>();

        var blockId = GameRegistryManager.getBlockId(plantBlock);
        long blockSeed = level.getSeed() ^ (blockId != null ? (long) blockId.hashCode() * 31L : 12345L);
        level.random.setSeed(blockSeed);

        collectAndKillEntities(level, null);
        collectAndClear(level, null, null, blockSeed, false);

        var ground = findSuitableGround(plantBlock, level);
        if (ground == null) return null;
        collectAndKillEntities(level, null);

        var plantPos = SIM_ORIGIN;
        var groundPos = plantPos.relative(ground.side());

        level.setBlock(groundPos, ground.block().defaultBlockState(), FLAG_NO_UPDATE);
        level.setBlock(plantPos, plantBlock.defaultBlockState(), FLAG_NO_UPDATE);

        int stages = growPlant(plantBlock, level, plantPos, RandomSource.create(blockSeed), blockSeed);
        var matureLoot = simulateMatureLoot(plantBlock, level, ground, blockSeed);
        addDrops(drops, matureLoot);

        boolean isBig = hasTallGrowth(level, plantPos);
        var worldDrops = new Reference2DoubleOpenHashMap<Item>();
        collectAndClear(level, worldDrops, groundPos, blockSeed, isBig);
        collectAndKillEntities(level, worldDrops);

        for (var e : worldDrops.reference2DoubleEntrySet()) {
            if (!drops.containsKey(e.getKey())) drops.put(e.getKey(), e.getDoubleValue());
        }

        if (drops.isEmpty()) return null;
        if (stages <= 1) stages = 2;
        return new SimulationResult(drops, stages);
    }

    private Reference2DoubleMap<Item> simulateMatureLoot(Block block, ServerLevel level, @Nullable GroundResult ground, long blockSeed) {
        var drops = new Reference2DoubleOpenHashMap<Item>();
        var lootPos = SIM_ORIGIN;
        var oldState = level.getBlockState(lootPos);

        final BlockPos groundPos = ground != null ? lootPos.relative(ground.side()) : null;
        final BlockState oldGroundState = groundPos != null ? level.getBlockState(groundPos) : null;

        if (groundPos != null) level.setBlock(groundPos, ground.block().defaultBlockState(), FLAG_NO_UPDATE);

        try (var ignored = Scope.of(() -> {
            level.setBlock(lootPos, oldState, FLAG_NO_UPDATE);
            if (groundPos != null) level.setBlock(groundPos, oldGroundState, FLAG_NO_UPDATE);
        })) {
            var state = block.defaultBlockState();
            var ageProp = findAgeProperty(block);
            if (ageProp != null) {
                int max = ageMaxCache.getInt(block);
                if (max == 0) {
                    for (int v : ageProp.getPossibleValues()) if (v > max) max = v;
                    ageMaxCache.put(block, max);
                }
                state = state.setValue(ageProp, max);
            }

            level.setBlock(lootPos, state, FLAG_NO_UPDATE);

            var lootTable = level.getServer().reloadableRegistries().getLootTable(block.getLootTable());

            int samples = 50;
            double sampleMultiplier = 1.0 / samples;

            for (int i = 0; i < samples; i++) {
                long sampleSeed = blockSeed + (676767L + i) * 31L;
                level.random.setSeed(sampleSeed);
                var params = new LootParams.Builder(level)
                        .withParameter(LootContextParams.BLOCK_STATE, state)
                        .withParameter(LootContextParams.ORIGIN, Vec3.atLowerCornerOf(lootPos))
                        .withParameter(LootContextParams.THIS_ENTITY, PlantSimulator.this.fakePlayer)
                        .withParameter(LootContextParams.TOOL, ItemStack.EMPTY)
                        .create(LootContextParamSets.BLOCK);

                var context = new LootContext.Builder(params).withOptionalRandomSource(RandomSource.create(sampleSeed)).create(Optional.empty());
                PlantSimulator.this.fakePlayer.setPos(lootPos.getX() + 0.5, lootPos.getY() + 0.5, lootPos.getZ() + 0.5);

                var lootDrops = new ObjectArrayList<ItemStack>();
                if (lootTable != LootTable.EMPTY) lootTable.getRandomItems(context, lootDrops::add);

                if (lootDrops.isEmpty()) lootDrops.addAll(Block.getDrops(state, level, lootPos,
                        level.getBlockEntity(lootPos), PlantSimulator.this.fakePlayer, ItemStack.EMPTY));

                for (var stack : lootDrops) addDrop(drops, stack, sampleMultiplier);
            }

            for (var entry : drops.reference2DoubleEntrySet()) {
                double val = entry.getDoubleValue();
                if (val > 0.0 && val < 1.0) {
                    double rounded = Math.round(val * 20.0) / 20.0;
                    entry.setValue(Math.max(0.05, rounded));
                }
            }

        } catch (Throwable e) {
            ComplexityAnalyzer.LOGGER.error(PLANT_SIMULATOR, "Loot error for {}: {}", GameRegistryManager.getBlockId(block), e.getMessage());
        }
        return drops;
    }

    private SimulationResult simulate(Block plantBlock, ServerLevel level) {
        var cached = cache.get(plantBlock);
        if (cached != null) return cached == EMPTY_SIMULATION ? null : cached;
        var result = runSimulation(plantBlock, level);
        cache.put(plantBlock, result != null ? result : EMPTY_SIMULATION);
        return result;
    }

    @Nullable
    private GroundResult findSuitableGround(Block plantBlock, ServerLevel level) {
        var cached = groundCache.get(plantBlock);
        if (cached != null) return cached == NO_GROUND ? null : cached;
        var plantPos = SIM_ORIGIN;
        var plantState = plantBlock.defaultBlockState();
        var result = tryFindGround(plantPos, plantState, level, PRIORITY_GROUNDS);
        if (result != null) {
            groundCache.put(plantBlock, result);
            return result;
        }

        result = tryFindGround(plantPos, plantState, level, GameRegistryManager.getAllBlocks());
        groundCache.put(plantBlock, result != null ? result : NO_GROUND);
        return result;
    }

    @Nullable
    private GroundResult tryFindGround(BlockPos plantPos, BlockState plantState, ServerLevel level, Iterable<Block> blocks) {
        for (var dir : Direction.values()) {
            mutablePos.setWithOffset(plantPos, dir);
            for (var b : blocks) {
                if (b instanceof EntityBlock) continue;
                if (tryGroundWithSetBlock(b.defaultBlockState(), plantState, level, mutablePos, plantPos)) {
                    return new GroundResult(b, dir);
                }
            }
        }
        return null;
    }

    private boolean tryGroundWithSetBlock(BlockState candidateState, BlockState plantState, ServerLevel level, BlockPos groundPos, BlockPos plantPos) {
        var chunk = level.getChunkAt(groundPos);
        var section = chunk.getSection(chunk.getSectionIndex(groundPos.getY()));
        int x = groundPos.getX() & 15;
        int y = groundPos.getY() & 15;
        int z = groundPos.getZ() & 15;

        var oldState = section.setBlockState(x, y, z, candidateState, false);
        boolean survives = plantState.canSurvive(level, plantPos);
        section.setBlockState(x, y, z, oldState, false);
        return survives;
    }

    private int growPlant(Block plantBlock, ServerLevel level, BlockPos plantPos, RandomSource random, long blockSeed) {
        int bonemealUses = 0;
        var startState = level.getBlockState(plantPos);
        int stageCount = estimateGrowthStages(plantBlock);
        var bm = (plantBlock instanceof BonemealableBlock b) ? b : null;

        for (int tick = 0; tick < MAX_TICKS; tick++) {
            long tickSeed = blockSeed + (long) tick * 10007L;
            random.setSeed(tickSeed);
            level.random.setSeed(tickSeed);

            var current = level.getBlockState(plantPos);
            if (current.getBlock() != plantBlock) break;

            boolean canUseBonemeal = bm != null && bonemealUses < MAX_BONEMEAL;
            try {
                if (canUseBonemeal && bm.isValidBonemealTarget(level, plantPos, current)) {
                    bm.performBonemeal(level, random, plantPos, current);
                    bonemealUses++;
                } else if (current.isRandomlyTicking()) {
                    current.randomTick(level, plantPos, random);
                }
            } catch (Throwable ignored) {
            }

            var after = level.getBlockState(plantPos);
            if (after.isAir() || after.getBlock() != plantBlock) break;
            var ageProp = findAgeProperty(after.getBlock());
            if (ageProp != null) {
                int val = after.getValue(ageProp);
                int max = ageMaxCache.getInt(after.getBlock());
                if (max == 0) {
                    for (int v : ageProp.getPossibleValues()) if (v > max) max = v;
                    ageMaxCache.put(after.getBlock(), max);
                }
                if (val >= max) break;
            }
        }
        var endState = level.getBlockState(plantPos);
        return endState.equals(startState) ? 1 : stageCount;
    }

    private int estimateGrowthStages(Block block) {
        var ageProp = findAgeProperty(block);
        if (ageProp == null) return 2;
        if (ageMaxCache.containsKey(block)) return Math.max(2, ageMaxCache.getInt(block) + 1);

        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (int v : ageProp.getPossibleValues()) {
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        ageMaxCache.put(block, max);
        return Math.max(2, max - min + 1);
    }

    private void ensurePlatform(ServerLevel level) {
        if (platformReady) return;

        int chunkRadius = (SEARCH_RADIUS >> 4) + 1;
        for (int cx = -chunkRadius; cx <= chunkRadius; cx++) {
            for (int cz = -chunkRadius; cz <= chunkRadius; cz++) {
                var cp = new ChunkPos(originChunkX + cx, originChunkZ + cz);
                level.getChunkSource().addRegionTicket(TicketType.FORCED, cp, 2, cp);
            }
        }

        int r = BARRIER_RADIUS;
        int maxY = Math.min(level.getMaxBuildHeight() - 1, simOriginY + HEIGHT_ABOVE);
        int baseY = simOriginY - DEPTH_BELOW;

        var barrier = Blocks.BARRIER.defaultBlockState();
        var light = Blocks.LIGHT.defaultBlockState().setValue(LightBlock.LEVEL, 15);
        var air = Blocks.AIR.defaultBlockState();

        for (int y = baseY; y <= maxY; y++) {
            boolean isFloor = y == baseY;
            boolean isRoof = y == maxY;
            boolean isLightLayer = y == maxY - 1;

            for (int x = -r; x <= r; x++) {
                boolean isWallX = x == -r || x == r;
                int worldX = simOriginX + x;

                for (int z = -r; z <= r; z++) {
                    boolean isWallZ = z == -r || z == r;
                    mutablePos.set(worldX, y, simOriginZ + z);

                    try {
                        var current = level.getBlockState(mutablePos);
                        if (isFloor || isRoof || isWallX || isWallZ) {
                            if (!current.is(Blocks.BARRIER)) level.setBlock(mutablePos, barrier, 3);
                        } else if (isLightLayer) {
                            if (!current.is(Blocks.LIGHT)) level.setBlock(mutablePos, light, 3);
                        } else if (!current.isAir()) {
                            level.setBlock(mutablePos, air, 3);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        collectAndKillEntities(level, null);
        platformReady = true;
    }

    private void releasePlatform(ServerLevel level) {
        if (!platformReady) return;
        int chunkRadius = (SEARCH_RADIUS >> 4) + 1;
        for (int cx = -chunkRadius; cx <= chunkRadius; cx++) {
            for (int cz = -chunkRadius; cz <= chunkRadius; cz++) {
                var cp = new ChunkPos(originChunkX + cx, originChunkZ + cz);
                level.getChunkSource().removeRegionTicket(TicketType.FORCED, cp, 2, cp);
            }
        }
        platformReady = false;
    }

    private void collectAndKillEntities(ServerLevel level, @Nullable Reference2DoubleMap<Item> drops) {
        int r = SEARCH_RADIUS + 2;
        var box = new AABB(simOriginX - r, simOriginY - DEPTH_BELOW - 1, simOriginZ - r,
                simOriginX + r, simOriginY + HEIGHT_ABOVE + 1, simOriginZ + r);
        boolean drop = drops != null;
        for (var entity : level.getEntities(null, box)) {
            if (entity instanceof Player) continue;
            if (entity instanceof ItemEntity itemEntity && drop) addDrop(drops, itemEntity.getItem(), 1.0);
            entity.discard();
        }
    }

    private void collectAndClear(ServerLevel level, @Nullable Reference2DoubleMap<Item> drops, @Nullable BlockPos groundPos, long blockSeed, boolean fullBox) {
        long groundPosLong = groundPos != null ? groundPos.asLong() : BlockPos.asLong(simOriginX, simOriginY - 1, simOriginZ);
        var air = Blocks.AIR.defaultBlockState();
        boolean shouldCollectDrops = drops != null;

        int r = fullBox ? BARRIER_RADIUS : 2;
        int minY = fullBox ? (simOriginY - DEPTH_BELOW) : (simOriginY - 1);
        int maxY = fullBox ? Math.min(level.getMaxBuildHeight() - 1, simOriginY + HEIGHT_ABOVE) : (simOriginY + 4);

        for (int y = minY + 1; y < maxY; y++) {
            for (int x = -r + 1; x < r; x++) {
                int worldX = simOriginX + x;
                for (int z = -r + 1; z < r; z++) {
                    mutablePos.set(worldX, y, simOriginZ + z);
                    if (mutablePos.asLong() == groundPosLong) continue;

                    try {
                        var state = level.getBlockState(mutablePos);
                        if (state.isAir() || isManagedPlatformBlock(state)) continue;
                        if (shouldCollectDrops) collectDropsAt(level, mutablePos, state, drops, blockSeed);
                        level.setBlock(mutablePos, air, FLAG_NO_UPDATE);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private void collectDropsAt(ServerLevel level, BlockPos pos, BlockState state, Reference2DoubleMap<Item> drops, long blockSeed) {
        try {
            if (state.is(BlockTags.LEAVES)) addDrop(drops, state.getBlock().asItem(), 1.0);
            fakePlayer.setPos(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            level.random.setSeed(blockSeed ^ pos.asLong());
            for (var stack : Block.getDrops(state, level, pos, level.getBlockEntity(pos), fakePlayer, ItemStack.EMPTY)) {
                addDrop(drops, stack, 1.0);
            }
        } catch (Throwable ignored) {
        }
    }

    private void addDrop(Reference2DoubleMap<Item> drops, Item item, double amount) {
        if (amount > 0.0) drops.put(item, drops.getDouble(item) + amount);
    }

    private void addDrop(Reference2DoubleMap<Item> drops, ItemStack stack, double multiplier) {
        if (!stack.isEmpty()) addDrop(drops, stack.getItem(), stack.getCount() * multiplier);
    }

    private void addDrops(Reference2DoubleMap<Item> target, Reference2DoubleMap<Item> source) {
        for (var entry : source.reference2DoubleEntrySet()) addDrop(target, entry.getKey(), entry.getDoubleValue());
    }

    private boolean isManagedPlatformBlock(BlockState state) {
        return state.is(Blocks.BARRIER) || state.is(Blocks.LIGHT);
    }

    private IntegerProperty findAgeProperty(Block b) {
        var cached = agePropCache.get(b);
        if (cached != null) return cached == NO_AGE ? null : cached;

        for (var prop : b.defaultBlockState().getProperties()) {
            if (prop instanceof IntegerProperty ip && ip.getName().equals(AGE_PROPERTY_NAME)) {
                agePropCache.put(b, ip);
                return ip;
            }
        }

        agePropCache.put(b, NO_AGE);
        return null;
    }

    public record SimulationResult(Reference2DoubleMap<Item> drops, int growthStages) {
    }

    private record GroundResult(Block block, Direction side) {
    }
}