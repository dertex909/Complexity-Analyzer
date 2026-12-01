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

package org.complexityanalyzer.resource.sources;

import com.mojang.authlib.GameProfile;
import it.unimi.dsi.fastutil.objects.*;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageEffects;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Skeleton;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import org.complexityanalyzer.ComplexityAnalyzer;
import org.complexityanalyzer.cache.util.Fingerprints;
import org.complexityanalyzer.config.ComplexityConfig;
import org.complexityanalyzer.core.GameRegistryManager;
import org.complexityanalyzer.resource.IResourceSource;
import org.complexityanalyzer.resource.data.BaseResourceData;
import org.complexityanalyzer.resource.data.KillCondition;
import org.complexityanalyzer.resource.data.MobDropData;
import org.complexityanalyzer.resource.providers.MobPropertyProvider;
import org.complexityanalyzer.util.LogFilter;
import org.complexityanalyzer.util.ProbeScope;
import org.complexityanalyzer.util.Scope;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.complexityanalyzer.cache.ResourceCache.MOB_DROP;
import static org.complexityanalyzer.util.LogMarkers.MOB_DROP_SOURCE;

public class MobDropSource implements IResourceSource {
    private static final int SIMULATION_COUNT = 500;
    private static final int LOGIC_VERSION = 2;
    private final MobPropertyProvider mobProvider;

    private volatile Reference2ObjectMap<Item, ObjectList<MobDropData>> dropMap = Reference2ObjectMaps.emptyMap();

    public MobDropSource(MobPropertyProvider mobProvider) {
        this.mobProvider = mobProvider;
    }

    private static void writeData(FriendlyByteBuf buf, MobDropData data) {
        var mobId = GameRegistryManager.getEntityTypeId(data.sourceMob());
        buf.writeNullable(mobId, FriendlyByteBuf::writeResourceLocation);
        buf.writeDouble(data.averageYield());
        buf.writeEnum(data.condition());
    }

    @Nullable
    private static MobDropData readData(FriendlyByteBuf buf, Item item) {
        var mobId = buf.readNullable(FriendlyByteBuf::readResourceLocation);
        double yield = buf.readDouble();
        var condition = buf.readEnum(KillCondition.class);
        if (mobId == null) return null;
        var mob = GameRegistryManager.getEntityType(mobId);
        return (mob == null) ? null : new MobDropData(item, mob, yield, condition);
    }

    @Override
    public void initialize(Level level) {
        if (!(level instanceof ServerLevel serverLevel)) {
            ComplexityAnalyzer.LOGGER.error(MOB_DROP_SOURCE, "Initialize called with non-server level. Aborting.");
            return;
        }

        var server = serverLevel.getServer();
        var localDropMap = new Reference2ObjectOpenHashMap<Item, ObjectList<MobDropData>>();

        boolean cacheEnabled = ComplexityConfig.ENABLE_CACHE.get();
        var cacheFile = cacheEnabled ? MOB_DROP.file(server) : null;
        long[] fingerprint = cacheFile != null ? computeFingerprint() : null;
        if (cacheFile != null) {
            int restored = MOB_DROP.load(cacheFile, fingerprint, MobDropSource::readData, localDropMap);
            if (restored >= 0) {
                ComplexityAnalyzer.LOGGER.info(MOB_DROP_SOURCE, "Loaded {} drop entries from cache (loot simulation skipped).", restored);
                this.dropMap = localDropMap;
                return;
            }
        }

        ObjectList<EntityType<?>> entityTypes;
        try {
            if (server.isSameThread()) {
                var types = new ObjectArrayList<EntityType<?>>();
                for (var type : GameRegistryManager.getAllEntityTypes()) types.add(type);
                entityTypes = types;
            } else {
                entityTypes = CompletableFuture.supplyAsync(() -> {
                    var types = new ObjectArrayList<EntityType<?>>();
                    for (var type : GameRegistryManager.getAllEntityTypes()) types.add(type);
                    return types;
                }, server).join();
            }
        } catch (Exception e) {
            ComplexityAnalyzer.LOGGER.error(MOB_DROP_SOURCE, "Failed to get entity types from server thread. Aborting.", e);
            return;
        }

        if (server.isSameThread()) {
            processMobDrops(serverLevel, entityTypes, localDropMap);
        } else {
            CompletableFuture.runAsync(() -> processMobDrops(serverLevel, entityTypes, localDropMap), server).join();
        }

        if (cacheFile != null) MOB_DROP.save(cacheFile, fingerprint, MobDropSource::writeData, localDropMap);

        this.dropMap = localDropMap;
    }

    private long[] computeFingerprint() {
        return new long[]{Fingerprints.fnvLong(Fingerprints.FNV_OFFSET, LOGIC_VERSION), Fingerprints.hashMods(), Fingerprints.hashAllEntities()};
    }

    private void processMobDrops(ServerLevel serverLevel, ObjectList<EntityType<?>> entityTypes, Reference2ObjectMap<Item, ObjectList<MobDropData>> targetMap) {
        ComplexityAnalyzer.LOGGER.debug(MOB_DROP_SOURCE, "Initializing MobDropSource by simulating mob loot tables on the server thread...");
        long startTime = System.currentTimeMillis();
        registerSpecialDrops(targetMap);

        try (var ignoredLog = LogFilter.open(); var ignoredProbe = ProbeScope.open()) {
            int processedEntities = runSimulation(serverLevel, entityTypes, targetMap);
            long duration = System.currentTimeMillis() - startTime;
            ComplexityAnalyzer.LOGGER.info(MOB_DROP_SOURCE, "MobDropSource initialized. Processed {} valid entities. Found drop info for {} unique items. Time: {}ms",
                    processedEntities, targetMap.size(), duration);
        } catch (Exception e) {
            ComplexityAnalyzer.LOGGER.error(MOB_DROP_SOURCE, "A critical error occurred during simulation.", e);
        }
    }

    private int runSimulation(ServerLevel level, ObjectList<EntityType<?>> entityTypes, Reference2ObjectMap<Item, ObjectList<MobDropData>> targetMap) {
        var server = level.getServer();
        var fakePlayerProfile = new GameProfile(UUID.randomUUID(), "[ComplexityAnalyzer]");
        var fakePlayer = new ServerPlayer(server, level, fakePlayerProfile, ClientInformation.createDefault());
        var damageSources = createDamageSources(level, fakePlayer);

        try (var ignoredScope = Scope.of(() -> {
            fakePlayer.discard();
            for (var ds : damageSources) {
                var e = ds.getEntity();
                if (e != null && e != fakePlayer) e.discard();
                var d = ds.getDirectEntity();
                if (d != null && d != fakePlayer) d.discard();
            }
        })) {
            int processed = 0;
            for (var entityType : entityTypes) {
                if (processSingleEntityType(level, entityType, damageSources, targetMap)) processed++;
            }
            return processed;
        }
    }

    private boolean processSingleEntityType(ServerLevel level, EntityType<?> entityType, ObjectList<DamageSource> damageSources,
                                            Reference2ObjectMap<Item, ObjectList<MobDropData>> targetMap) {
        if (entityType.getCategory() == MobCategory.MISC) return false;

        var lootTable = level.getServer().reloadableRegistries().getLootTable(entityType.getDefaultLootTable());
        if (lootTable == LootTable.EMPTY) return false;

        var entityInstance = tryCreateEntity(level, entityType);
        if (entityInstance == null) return false;

        try (var ignoredEntityScope = Scope.of(entityInstance::discard)) {
            var victim = new Victim(entityType, entityInstance, lootTable);
            mergeDrops(entityType, sampleVictim(level, victim, damageSources), targetMap);
            if (entityInstance instanceof Animal) mobProvider.markRenewable(entityType);
            return true;
        }
    }

    @Nullable
    private Entity tryCreateEntity(ServerLevel level, EntityType<?> entityType) {
        try {
            var entity = entityType.create(level);
            if (entity == null) {
                ComplexityAnalyzer.LOGGER.debug(MOB_DROP_SOURCE, "Creating entity {} returned null, skipping.", GameRegistryManager.getEntityTypeId(entityType));
                return null;
            }

            var spawnPos = level.getSharedSpawnPos();
            entity.setPos(spawnPos.getX() + 0.5, spawnPos.getY() + 0.5, spawnPos.getZ() + 0.5);
            return entity;
        } catch (Exception e) {
            ComplexityAnalyzer.LOGGER.debug(MOB_DROP_SOURCE, "Failed to create entity {} for simulation: {}", GameRegistryManager.getEntityTypeId(entityType), e.getMessage());
            return null;
        }
    }

    private ObjectList<DamageSource> createDamageSources(ServerLevel level, ServerPlayer player) {
        var sources = new ObjectArrayList<DamageSource>();
        var ds = level.damageSources();

        var spawnPos = level.getSharedSpawnPos();
        double sx = spawnPos.getX() + 0.5;
        double sy = spawnPos.getY() + 0.5;
        double sz = spawnPos.getZ() + 0.5;

        player.setPos(sx, sy, sz);

        sources.add(ds.playerAttack(player));
        sources.add(ds.onFire());
        sources.add(ds.lava());
        sources.add(ds.freeze());
        sources.add(ds.drown());
        sources.add(ds.lightningBolt());
        sources.add(ds.magic());
        sources.add(ds.fall());

        var skeleton = new Skeleton(EntityType.SKELETON, level);
        skeleton.setPos(sx, sy, sz);
        var arrow = new Arrow(EntityType.ARROW, level);
        arrow.setPos(sx, sy, sz);
        arrow.setOwner(skeleton);
        sources.add(ds.arrow(arrow, skeleton));

        return sources;
    }

    private void simulateKillMethod(ServerLevel level, Entity entityInstance, LootTable lootTable,
                                    DamageSource ds, Reference2ObjectMap<Item, DropStatistics> combinedDrops) {
        var causing = ds.getEntity();
        var direct = ds.getDirectEntity();

        boolean isFire = ds.is(DamageTypeTags.IS_FIRE) || ds.type().effects() == DamageEffects.BURNING;
        boolean isFreezing = ds.is(DamageTypeTags.IS_FREEZING) || ds.type().effects() == DamageEffects.FREEZING;

        var condition = ds.getEntity() instanceof Skeleton ? KillCondition.SKELETON_ARROW : KillCondition.NORMAL;
        var entityTypeId = GameRegistryManager.getEntityTypeId(entityInstance.getType());
        long entityHash = entityTypeId != null ? entityTypeId.hashCode() : 0;
        long baseSeed = entityHash ^ ((long) ds.getMsgId().hashCode() << 16);

        for (int i = 0; i < SIMULATION_COUNT; i++) {
            try {
                var builder = new LootParams.Builder(level)
                        .withParameter(LootContextParams.THIS_ENTITY, entityInstance)
                        .withParameter(LootContextParams.ORIGIN, entityInstance.position())
                        .withParameter(LootContextParams.DAMAGE_SOURCE, ds);

                if (causing != null) {
                    builder.withParameter(LootContextParams.ATTACKING_ENTITY, causing);
                    if (causing instanceof Player player) {
                        builder.withParameter(LootContextParams.LAST_DAMAGE_PLAYER, player);
                    }
                }

                if (direct != null) builder.withParameter(LootContextParams.DIRECT_ATTACKING_ENTITY, direct);
                var lootParams = builder.create(LootContextParamSets.ENTITY);
                var context = new LootContext.Builder(lootParams)
                        .withOptionalRandomSource(RandomSource.create(baseSeed + i)).create(Optional.empty());

                var drops = new ObjectArrayList<ItemStack>();
                if (isFire) entityInstance.setRemainingFireTicks(100);
                if (isFreezing) entityInstance.setTicksFrozen(300);

                try (var ignoredScope = Scope.of(() -> {
                    if (isFire) entityInstance.clearFire();
                    if (isFreezing) entityInstance.setTicksFrozen(0);
                })) {
                    lootTable.getRandomItems(context, drops::add);
                }

                for (var stack : drops) {
                    combinedDrops.computeIfAbsent(stack.getItem(), k -> new DropStatistics()).addDrop(condition, stack.getCount());
                }
            } catch (Exception e) {
                ComplexityAnalyzer.LOGGER.error(MOB_DROP_SOURCE, "Exception during loot simulation for {} with damage source {}",
                        entityInstance.getType().getDescriptionId(), ds.getMsgId(), e);
            }
        }
    }

    private Reference2ObjectMap<Item, DropStatistics> sampleVictim(ServerLevel level, Victim v, ObjectList<DamageSource> sources) {
        var combinedDrops = new Reference2ObjectOpenHashMap<Item, DropStatistics>();
        for (var ds : sources) {
            if (ds.getEntity() instanceof Skeleton && v.type() != EntityType.CREEPER) continue;
            simulateKillMethod(level, v.entity(), v.lootTable(), ds, combinedDrops);
        }
        return combinedDrops;
    }

    private void mergeDrops(EntityType<?> type, Reference2ObjectMap<Item, DropStatistics> combinedDrops, Reference2ObjectMap<Item, ObjectList<MobDropData>> targetMap) {
        combinedDrops.forEach((item, stats) -> {
            if (stats.hasDrops()) targetMap.computeIfAbsent(item, k -> new ObjectArrayList<>())
                    .add(new MobDropData(item, type, stats.getAverageYield(), stats.getBestCondition()));
        });
    }

    @Override
    public boolean canProvide(Item item) {
        return dropMap.containsKey(item);
    }

    @Override
    @Nullable
    public BaseResourceData analyze(Item item) {
        var list = dropMap.get(item);
        if (list == null || list.isEmpty()) return null;
        if (list.size() == 1) return calculateComplexityForDrop(item, list.getFirst());
        BaseResourceData best = null;
        for (var data : list) {
            var current = calculateComplexityForDrop(item, data);
            if (current == null) continue;
            if (best == null || current.getBaseFactor() < best.getBaseFactor()) best = current;
        }
        return best;
    }

    public ObjectList<MobDropData> getDropsForEntity(EntityType<?> entityType) {
        var results = new ObjectArrayList<MobDropData>();
        var currentMap = this.dropMap;
        for (var allDrops : currentMap.values()) {
            for (var data : allDrops) if (data.sourceMob() == entityType) results.add(data);
        }
        return results;
    }

    @Nullable
    private BaseResourceData calculateComplexityForDrop(Item item, MobDropData data) {
        var victimMobType = data.sourceMob();
        var victimProps = mobProvider.getProperties(victimMobType);
        if (victimProps == null) return null;
        double victimCombatPower = victimProps.calculateCombatPower();
        double victimRarityMultiplier = mobProvider.getRarity(victimMobType);
        double specialConditionCost = data.condition().calculateExtraCost(mobProvider);
        boolean renewable = mobProvider.isRenewable(victimMobType);
        double effectiveRarity = renewable ? 1.0 : victimRarityMultiplier;

        double baseKillComplexity = (victimCombatPower * effectiveRarity) / data.averageYield();
        double finalComplexity = (baseKillComplexity + specialConditionCost) * ComplexityConfig.MOB_DIFFICULTY_SCALER.get();

        var details = "From %s (Yield: %.2f/kill, Rarity: %.1fx%s, Method: %s)".formatted(
                victimMobType.getDescription().getString(),
                data.averageYield(),
                victimRarityMultiplier,
                renewable ? ", renewable" : "",
                data.condition().getDisplayName()
        );

        return new BaseResourceData.Builder(item, this)
                .sourceType(BaseResourceData.ResourceSourceType.MOB_DROP)
                .baseFactor(finalComplexity)
                .sourceSpecifier(victimMobType.getDescriptionId())
                .details(details).build();
    }

    @Override
    public BaseResourceData.ResourceSourceType getSourceType() {
        return BaseResourceData.ResourceSourceType.MOB_DROP;
    }

    @Override
    public boolean requiresServerThread() {
        return true;
    }

    @Override
    public int getPriority() {
        return 20;
    }

    @Override
    public String getName() {
        return "MobDropSource";
    }

    private void registerSpecialDrops(Reference2ObjectMap<Item, ObjectList<MobDropData>> targetMap) {
        addSpecialDrop(targetMap, Items.NETHER_STAR, EntityType.WITHER, KillCondition.BOSS_KILL);
        addSpecialDrop(targetMap, Items.DRAGON_EGG, EntityType.ENDER_DRAGON, KillCondition.BOSS_KILL);

        addSpecialDrop(targetMap, Items.ZOMBIE_HEAD, EntityType.ZOMBIE, KillCondition.CHARGED_CREEPER);
        addSpecialDrop(targetMap, Items.SKELETON_SKULL, EntityType.SKELETON, KillCondition.CHARGED_CREEPER);
        addSpecialDrop(targetMap, Items.CREEPER_HEAD, EntityType.CREEPER, KillCondition.CHARGED_CREEPER);
        addSpecialDrop(targetMap, Items.PIGLIN_HEAD, EntityType.PIGLIN, KillCondition.CHARGED_CREEPER);
        addSpecialDrop(targetMap, Items.WITHER_SKELETON_SKULL, EntityType.WITHER_SKELETON, KillCondition.CHARGED_CREEPER);

        ComplexityAnalyzer.LOGGER.debug(MOB_DROP_SOURCE, "Registered special hardcoded drops (bosses & mob heads).");
    }

    private void addSpecialDrop(Reference2ObjectMap<Item, ObjectList<MobDropData>> map, Item item, EntityType<?> type, KillCondition condition) {
        map.computeIfAbsent(item, k -> new ObjectArrayList<>()).add(new MobDropData(item, type, 1.0, condition));
    }

    private record Victim(EntityType<?> type, Entity entity, LootTable lootTable) {
    }

    private static class DropStatistics {
        private final Reference2IntMap<KillCondition> dropsByCondition = new Reference2IntOpenHashMap<>();
        private KillCondition bestCondition = KillCondition.NORMAL;
        private int maxCount = 0;

        public void addDrop(KillCondition condition, int count) {
            int newCount = dropsByCondition.mergeInt(condition, count, Integer::sum);
            if (newCount > maxCount) {
                maxCount = newCount;
                bestCondition = condition;
            }
        }

        public boolean hasDrops() {
            return maxCount > 0;
        }

        public double getAverageYield() {
            return (double) maxCount / SIMULATION_COUNT;
        }

        public KillCondition getBestCondition() {
            return bestCondition;
        }
    }
}