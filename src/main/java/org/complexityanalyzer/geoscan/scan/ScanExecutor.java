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

package org.complexityanalyzer.geoscan.scan;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.complexityanalyzer.ComplexityAnalyzer;
import org.complexityanalyzer.core.ThreadPoolManager;
import org.complexityanalyzer.geoscan.GeoDatabase;
import org.complexityanalyzer.geoscan.data.ChunkSnapshot;
import org.complexityanalyzer.geoscan.task.ChunkBatchProcessor;
import org.complexityanalyzer.geoscan.task.SpiralChunkSearcher;
import org.complexityanalyzer.geoscan.task.WorldScanner;
import org.complexityanalyzer.util.Scope;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static java.util.Locale.ROOT;
import static org.complexityanalyzer.geoscan.config.ScanConfig.BATCH_SAVE_THRESHOLD;
import static org.complexityanalyzer.util.LogMarkers.GEO_SCAN_EXECUTOR;

public class ScanExecutor {

    private final MinecraftServer server;
    private final GeoDatabase database;
    private final WorldScanner worldScanner;
    private final ChunkBatchProcessor batchProcessor;

    private final AtomicBoolean isShutdown = new AtomicBoolean(false);
    private final AtomicInteger activeWorkerCount = new AtomicInteger(0);

    private final AtomicInteger throttlePauseCount = new AtomicInteger(0);
    private final AtomicLong totalThrottleTimeMs = new AtomicLong(0);

    private final AtomicReference<SessionContext> sessionRef = new AtomicReference<>(null);

    private final ConcurrentHashMap<Thread, Boolean> workerThreads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ScanSession.BiomeKey, BufferedSnapshots> resultBuffers = new ConcurrentHashMap<>();

    private final ExecutorService analysisExecutor = ThreadPoolManager.getInstance().getForkJoinPool();
    private final ExecutorService workerExecutor = ThreadPoolManager.getInstance().getComputePool();

    public ScanExecutor(
            MinecraftServer server,
            GeoDatabase database,
            WorldScanner worldScanner,
            ChunkBatchProcessor batchProcessor
    ) {
        this.server = server;
        this.database = database;
        this.worldScanner = worldScanner;
        this.batchProcessor = batchProcessor;
    }

    public void execute(ScanSession newSession, Runnable onComplete) {
        if (isShutdown.get()) {
            onComplete.run();
            return;
        }

        var oldCtx = sessionRef.get();
        if (oldCtx != null) {
            oldCtx.session().invalidate();
            for (var worker : workerThreads.keySet()) LockSupport.unpark(worker);
        }

        long waitStart = System.currentTimeMillis();
        while (activeWorkerCount.get() > 0 && (System.currentTimeMillis() - waitStart) < 2000) Thread.onSpinWait();

        if (activeWorkerCount.get() > 0) {
            ComplexityAnalyzer.LOGGER.warn(GEO_SCAN_EXECUTOR, "{} old scan tasks still running after 2s wait", activeWorkerCount.get());
        }

        batchProcessor.resetForNewSession();

        if (isShutdown.get()) {
            onComplete.run();
            return;
        }

        worldScanner.clearStopRequest();
        throttlePauseCount.set(0);
        totalThrottleTimeMs.set(0);

        flushAllBuffers();
        resultBuffers.clear();

        var monitor = new MsptTracker(server, newSession.getProfile());
        var newCtx = new SessionContext(newSession, onComplete, monitor);
        sessionRef.set(newCtx);

        if (monitor.hasLimit()) {
            ComplexityAnalyzer.LOGGER.info(GEO_SCAN_EXECUTOR, "🚀 {} — vanilla generation, MSPT limit: {}", newSession.getProfile().displayName.toUpperCase(ROOT), Math.round(monitor.getMsptLimit()));
        } else {
            ComplexityAnalyzer.LOGGER.info(GEO_SCAN_EXECUTOR, "🚀 {} — vanilla generation, no MSPT limit", newSession.getProfile().displayName.toUpperCase(ROOT));
        }

        startWorker(newCtx);
    }

    public void stop() {
        var current = sessionRef.getAndSet(null);
        if (current == null) return;
        current.session().invalidate();
        worldScanner.requestStop();
        flushAllBuffers();
        logThrottleStats();
    }

    public void updateMsptMonitor() {
        var ctx = sessionRef.get();
        if (ctx != null) ctx.monitor().update();
    }

    public boolean isThrottled() {
        var ctx = sessionRef.get();
        return ctx != null && ctx.monitor().isThrottled();
    }

    public float getCurrentMspt() {
        var ctx = sessionRef.get();
        return ctx != null ? ctx.monitor().getCurrentMspt() : -1;
    }

    private void startWorker(SessionContext ctx) {
        if (isShutdown.get()) return;
        activeWorkerCount.incrementAndGet();
        var workerCount = Scope.of(activeWorkerCount::decrementAndGet);

        try {
            workerExecutor.execute(() -> workerLoop(ctx, workerCount));
        } catch (RejectedExecutionException e) {
            workerCount.close();
        }
    }

    private void workerLoop(SessionContext myCtx, Scope workerCount) {
        var self = Thread.currentThread();
        workerThreads.put(self, Boolean.TRUE);
        ComplexityAnalyzer.LOGGER.info(GEO_SCAN_EXECUTOR, "Worker started");

        final var mySession = myCtx.session();

        try (workerCount; var ignored = Scope.of(() -> {
            workerThreads.remove(self);
            ComplexityAnalyzer.LOGGER.info(GEO_SCAN_EXECUTOR, "Worker stopped");
        })) {
            while (!isShutdown.get() && !self.isInterrupted()) {
                var current = sessionRef.get();
                if (current != myCtx || !mySession.isValid()) {
                    ComplexityAnalyzer.LOGGER.debug(GEO_SCAN_EXECUTOR, "Stopping — session changed or invalidated");
                    break;
                }

                if (checkMemoryAndThrottling(myCtx)) {
                    if (sessionRef.get() != myCtx || !mySession.isValid()) {
                        ComplexityAnalyzer.LOGGER.debug(GEO_SCAN_EXECUTOR, "Stopping — session invalidated during pause");
                        break;
                    }
                    continue;
                }

                if (!mySession.hasAnyNeeds()) {
                    tryComplete(myCtx);
                    break;
                }

                var dims = mySession.getDimensionsWithNeeds();
                if (dims.isEmpty()) {
                    tryComplete(myCtx);
                    break;
                }

                var dimId = dims.get(ThreadLocalRandom.current().nextInt(dims.size()));
                var dimension = ResourceKey.create(Registries.DIMENSION, dimId);

                var biomeId = mySession.getRandomNeededBiome(dimId);
                if (biomeId == null) continue;

                var biomeKey = ResourceKey.create(Registries.BIOME, biomeId);

                scanArea(myCtx, dimension, biomeKey);
            }
        } catch (Exception e) {
            if (!isShutdown.get()) ComplexityAnalyzer.LOGGER.error(GEO_SCAN_EXECUTOR, "Worker crashed", e);
        }
    }

    private boolean checkMemoryAndThrottling(SessionContext myCtx) {
        boolean throttled = myCtx.monitor().isThrottled();

        if (!throttled) return false;

        long pauseStart = System.currentTimeMillis();
        throttlePauseCount.incrementAndGet();

        var mySession = myCtx.session();
        while (myCtx.monitor().isThrottled() && !isShutdown.get()) {
            if (sessionRef.get() != myCtx || !mySession.isValid()) break;

            LockSupport.parkNanos(200_000_000L);
            if (Thread.currentThread().isInterrupted()) break;
        }

        long pauseDuration = System.currentTimeMillis() - pauseStart;
        totalThrottleTimeMs.addAndGet(pauseDuration);
        return true;
    }

    private void scanArea(SessionContext myCtx, ResourceKey<Level> dimension, ResourceKey<Biome> biomeKey) {
        var mySession = myCtx.session();
        var dimId = dimension.location();
        var biomeId = biomeKey.location();

        if (shouldStop(myCtx)) return;
        if (mySession.doesNotNeedBiome(dimId, biomeId)) return;
        if (checkMemoryAndThrottling(myCtx)) return;

        var startPos = worldScanner.findBiomeLocation(dimension, biomeKey, false);

        if (startPos == null || shouldStop(myCtx)) {
            mySession.abandonBiome(dimId, biomeId);
            return;
        }

        var ctx = new ScanContext(myCtx, dimension, biomeKey, dimId, biomeId);
        ctx.searcher.startAt(startPos.x, startPos.z);

        performScan(ctx);
        logResults(ctx);
    }

    private boolean shouldStop(SessionContext myCtx) {
        return !myCtx.session().isValid() || isShutdown.get() || sessionRef.get() != myCtx;
    }

    private boolean waitAndCheckStop(SessionContext myCtx) {
        return checkMemoryAndThrottling(myCtx) && shouldStop(myCtx);
    }

    private void performScan(ScanContext ctx) {
        while (true) {
            while (ctx.canContinue()) {
                drainCompletedAnalysis(ctx, false);
                if (waitAndCheckStop(ctx.myCtx)) break;
                var batch = collectBatch(ctx);
                if (batch.isEmpty()) {
                    if (handleEmptyBatch(ctx)) break;
                    continue;
                }
                ctx.emptyBatches = 0;
                if (waitAndCheckStop(ctx.myCtx)) break;
                int useful = enqueueBatchAnalysis(ctx, batch);
                if (useful > 0) {
                    ctx.stagnantBatches = 0;
                } else if (handleStagnantBatch(ctx)) {
                    break;
                }
            }

            drainCompletedAnalysis(ctx, true);

            if (ctx.found > 0 || shouldStop(ctx.myCtx) || ctx.mySession.doesNotNeedBiome(ctx.dimId, ctx.biomeId)) break;
            if (ctx.relocations >= 5 || relocateSearch(ctx, true)) {
                ctx.mySession.abandonBiome(ctx.dimId, ctx.biomeId);
                break;
            }
        }
    }

    private void drainCompletedAnalysis(ScanContext ctx, boolean waitForAll) {
        while (!ctx.pendingAnalysis.isEmpty()) {
            var next = ctx.pendingAnalysis.getFirst();
            if (!waitForAll && !next.isDone()) break;
            ctx.pendingAnalysis.removeFirst();
            ScanContext.AnalysisBatchResult batchResult;
            try {
                batchResult = next.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException e) {
                var cause = e.getCause() != null ? e.getCause() : e;
                ComplexityAnalyzer.LOGGER.warn(GEO_SCAN_EXECUTOR, "Analysis batch failed: {}", cause.getMessage());
                continue;
            }

            if (batchResult.claimed() > 0) ctx.stagnantBatches = 0;
            var results = batchResult.results();
            for (var result : results) {
                if (shouldStop(ctx.myCtx)) return;
                processResult(ctx, result);
            }
        }
    }

    private LongArrayList collectBatch(ScanContext ctx) {
        int batchSize = calculateBatchSize();
        var batch = new LongArrayList(batchSize);
        for (int i = 0; i < batchSize && ctx.scanned < ctx.maxScannedBudget; i++) {
            long packed = ctx.searcher.nextPacked();
            ctx.scanned++;
            if (ctx.mySession.tryMarkChunkPacked(ctx.dimId, packed)) batch.add(packed);
        }
        return batch;
    }

    private boolean handleEmptyBatch(ScanContext ctx) {
        ctx.emptyBatches++;
        if (ctx.emptyBatches < ctx.emptyBatchTolerance) return false;
        return relocateSearch(ctx, false);
    }

    private boolean handleStagnantBatch(ScanContext ctx) {
        ctx.stagnantBatches++;
        if (ctx.stagnantBatches < ctx.stagnantBatchTolerance) return false;
        return relocateSearch(ctx, true);
    }

    private boolean relocateSearch(ScanContext ctx, boolean forceFreshSearch) {
        if (waitAndCheckStop(ctx.myCtx)) return true;
        if (shouldStop(ctx.myCtx)) return true;
        drainCompletedAnalysis(ctx, true);
        boolean allowCachedLocation = !forceFreshSearch && (ctx.relocations % 3 != 2);
        var newPos = worldScanner.findBiomeLocation(
                ctx.dimension,
                ctx.biomeKey,
                true,
                allowCachedLocation
        );
        if (newPos == null || shouldStop(ctx.myCtx)) {
            ctx.mySession.abandonBiome(ctx.dimId, ctx.biomeId);
            return true;
        }

        ctx.searcher.startAt(newPos.x, newPos.z);
        ctx.transientAreaBiomeCache.clear();
        ctx.emptyBatches = 0;
        ctx.stagnantBatches = 0;
        ctx.scanned = 0;
        ctx.relocations++;
        return false;
    }

    private int enqueueBatchAnalysis(ScanContext ctx, LongArrayList batch) {
        var loadedChunks = batchProcessor.loadBatch(
                ctx.dimension,
                batch,
                ctx.mySession,
                ctx.transientAreaBiomeCache
        );
        if (loadedChunks.isEmpty()) return 0;

        var future = CompletableFuture.supplyAsync(() -> {
            var results = batchProcessor.analyzeLoadedBatch(loadedChunks, ctx.mySession);
            int claimed = 0;
            for (var result : results) {
                if (!ctx.mySession.isValid()) break;
                var biome = result.biome();
                if (!ctx.mySession.doesNotNeedBiome(ctx.dimId, biome)) claimed++;
            }
            return new ScanContext.AnalysisBatchResult(results, claimed);
        }, analysisExecutor);

        ctx.pendingAnalysis.add(future);
        while (ctx.pendingAnalysis.size() >= ctx.maxPendingAnalysisBatches) drainCompletedAnalysis(ctx, true);
        return loadedChunks.size();
    }

    private void processResult(ScanContext ctx, ChunkBatchProcessor.ScanResult result) {
        var snapshot = result.snapshot();
        var biome = result.biome();
        if (!database.analyzeSnapshotForRecon(snapshot)) return;
        if (ctx.mySession.tryClaimChunk(ctx.dimId, biome)) {
            worldScanner.recordDiscoveredBiomeChunk(ctx.dimension, biome, new ChunkPos(snapshot.chunkX(), snapshot.chunkZ()));
            saveToBuffer(ctx.dimId, biome, snapshot);
            ctx.mySession.recordChunkScanned();
            ctx.found++;
            ctx.foundByBiome.addTo(biome, 1);
        }
    }

    private void logResults(ScanContext ctx) {
        if (ctx.found == 0) return;
        var biomeStats = new StringBuilder();
        var it = ctx.foundByBiome.object2IntEntrySet().fastIterator();
        boolean first = true;
        while (it.hasNext()) {
            var entry = it.next();
            if (!first) biomeStats.append(", ");
            biomeStats.append(entry.getKey().getPath()).append(':').append(entry.getIntValue());
            first = false;
        }

        ComplexityAnalyzer.LOGGER.info(GEO_SCAN_EXECUTOR, "Scanned around {}: {} chunks ({})", ctx.biomeId.getPath(), ctx.found, biomeStats);
    }

    private int calculateBatchSize() {
        var ctx = sessionRef.get();
        if (ctx == null) return 1;
        var monitor = ctx.monitor();
        return ctx.session().getProfile().getBatchSize(monitor.getCurrentMspt(), monitor.hasLimit());
    }

    private void tryComplete(SessionContext myCtx) {
        if (!sessionRef.compareAndSet(myCtx, null)) return;

        myCtx.session().invalidate();

        flushAllBuffers();
        logThrottleStats();

        ComplexityAnalyzer.LOGGER.info(GEO_SCAN_EXECUTOR, "✅ Complete!");

        var callback = myCtx.onComplete();
        if (callback != null && !isShutdown.get()) try {
            server.execute(callback);
        } catch (Exception e) {
            ComplexityAnalyzer.LOGGER.warn(GEO_SCAN_EXECUTOR, "onComplete failed", e);
        }
    }

    private void logThrottleStats() {
        int pauses = throttlePauseCount.get();
        if (pauses > 0) ComplexityAnalyzer.LOGGER.info(GEO_SCAN_EXECUTOR,
                "Throttle stats: {} pauses, total pause time: {}ms", pauses, totalThrottleTimeMs.get());
    }

    private void saveToBuffer(ResourceLocation dim, ResourceLocation biome, ChunkSnapshot snapshot) {
        var key = new ScanSession.BiomeKey(dim, biome);
        var buffer = resultBuffers.computeIfAbsent(key, k -> new BufferedSnapshots());
        var batch = buffer.addAndDrainIfNeeded(snapshot);
        if (batch != null && !batch.isEmpty()) database.appendReconData(key.dim(), key.biome(), batch);
    }

    private void flushAllBuffers() {
        for (var entry : resultBuffers.entrySet()) {
            var key = entry.getKey();
            var remaining = entry.getValue().drainAll();
            if (!remaining.isEmpty()) database.appendReconData(key.dim(), key.biome(), remaining);
        }
    }

    public void shutdown() {
        isShutdown.set(true);
        var ctx = sessionRef.getAndSet(null);
        if (ctx != null) ctx.session().invalidate();

        for (var worker : workerThreads.keySet()) {
            LockSupport.unpark(worker);
            worker.interrupt();
        }
        flushAllBuffers();
    }

    private record SessionContext(ScanSession session, Runnable onComplete, MsptTracker monitor) {
    }

    private static final class BufferedSnapshots {
        private final ConcurrentLinkedQueue<ChunkSnapshot> queue = new ConcurrentLinkedQueue<>();
        private final AtomicInteger size = new AtomicInteger(0);
        private final AtomicBoolean draining = new AtomicBoolean(false);

        ObjectArrayList<ChunkSnapshot> addAndDrainIfNeeded(ChunkSnapshot snapshot) {
            queue.offer(snapshot);
            int currentSize = size.incrementAndGet();
            if (currentSize < BATCH_SAVE_THRESHOLD) return null;

            return tryDrain();
        }

        private ObjectArrayList<ChunkSnapshot> tryDrain() {
            if (!draining.compareAndSet(false, true)) return null;
            try (var ignored = Scope.of(() -> draining.set(false))) {
                if (size.get() >= BATCH_SAVE_THRESHOLD) {
                    var result = new ObjectArrayList<ChunkSnapshot>(BATCH_SAVE_THRESHOLD);
                    for (int i = 0; i < BATCH_SAVE_THRESHOLD; i++) {
                        var s = queue.poll();
                        if (s != null) {
                            size.decrementAndGet();
                            result.add(s);
                        }
                    }
                    return result;
                }
                return null;
            }
        }

        ObjectArrayList<ChunkSnapshot> drainAll() {
            while (!draining.compareAndSet(false, true)) Thread.onSpinWait();
            try (var ignored = Scope.of(() -> draining.set(false))) {
                var result = new ObjectArrayList<ChunkSnapshot>();
                ChunkSnapshot s;
                while ((s = queue.poll()) != null) {
                    size.decrementAndGet();
                    result.add(s);
                }
                return result;
            }
        }
    }

    private final class ScanContext {
        final SessionContext myCtx;
        final ScanSession mySession;
        final ResourceKey<Level> dimension;
        final ResourceKey<Biome> biomeKey;
        final ResourceLocation dimId;
        final ResourceLocation biomeId;
        final SpiralChunkSearcher searcher = new SpiralChunkSearcher();
        final Object2IntOpenHashMap<ResourceLocation> foundByBiome = new Object2IntOpenHashMap<>();
        final int maxScannedBudget;
        final int emptyBatchTolerance;
        final int stagnantBatchTolerance;
        final int maxPendingAnalysisBatches;
        final ObjectArrayList<CompletableFuture<AnalysisBatchResult>> pendingAnalysis = new ObjectArrayList<>();
        final Long2ObjectOpenHashMap<ResourceLocation> transientAreaBiomeCache = new Long2ObjectOpenHashMap<>();
        int scanned = 0;
        int found = 0;
        int emptyBatches = 0;
        int stagnantBatches = 0;
        int relocations = 0;

        ScanContext(SessionContext myCtx, ResourceKey<Level> dimension, ResourceKey<Biome> biomeKey,
                    ResourceLocation dimId, ResourceLocation biomeId) {
            this.myCtx = myCtx;
            this.mySession = myCtx.session();
            this.dimension = dimension;
            this.biomeKey = biomeKey;
            this.dimId = dimId;
            this.biomeId = biomeId;
            foundByBiome.defaultReturnValue(0);

            var policy = mySession.getProfile().policy(mySession.getChunksPerBiome());
            this.maxScannedBudget = policy.maxScannedBudget();
            this.emptyBatchTolerance = policy.emptyBatchTolerance();
            this.stagnantBatchTolerance = policy.stagnantBatchTolerance();
            this.maxPendingAnalysisBatches = policy.maxPendingAnalysisBatches();
        }

        boolean canContinue() {
            return scanned < maxScannedBudget && mySession.isValid() && sessionRef.get() == myCtx && !isShutdown.get()
                    && mySession.hasAnyNeeds() && !mySession.doesNotNeedBiome(dimId, biomeId);
        }

        record AnalysisBatchResult(ObjectList<ChunkBatchProcessor.ScanResult> results, int claimed) {
        }
    }
}