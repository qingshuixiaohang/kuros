package com.kuros.kurosbackend.interaction.service;

import com.kuros.kurosbackend.interaction.event.InteractionWindowMode;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

@Component
@ConditionalOnProperty(name = "app.interaction.async.enabled", havingValue = "true")
public class InteractionWindowAggregator {
    private static final Logger log = LoggerFactory.getLogger(InteractionWindowAggregator.class);
    private static final String LOCK_PREFIX = "lock:interaction-window-aggregator:shard:";
    private final InteractionEventInbox inbox;
    private final InteractionProjectionService projection;
    private final DistributedLock lock;
    private final Executor workerExecutor;
    private final int batchSize;
    private final int lockTtlSeconds;
    private final int maxAttempts;
    private final InteractionWindowMode mode;
    private final Timer flushTimer;
    private final Counter appliedGroups, appliedEvents, failedGroups;

    public InteractionWindowAggregator(InteractionEventInbox inbox, InteractionProjectionService projection, DistributedLock lock,
            int batchSize, int lockTtlSeconds, int maxAttempts, String mode, MeterRegistry meters) {
        this(inbox, projection, lock, Runnable::run, batchSize, lockTtlSeconds, maxAttempts, mode, meters);
    }

    @Autowired
    public InteractionWindowAggregator(InteractionEventInbox inbox, InteractionProjectionService projection, DistributedLock lock,
            @Qualifier("interactionWindowExecutor") Executor workerExecutor,
            @Value("${app.interaction.window.batch-size:500}") int batchSize,
            @Value("${app.interaction.window.lock-ttl-seconds:30}") int lockTtlSeconds,
            @Value("${app.interaction.window.max-attempts:3}") int maxAttempts,
            @Value("${app.interaction.window.mode:legacy}") String mode,
            MeterRegistry meters) {
        this.inbox = inbox;
        this.projection = projection;
        this.lock = lock;
        this.workerExecutor = workerExecutor;
        this.batchSize = batchSize;
        this.lockTtlSeconds = lockTtlSeconds;
        this.maxAttempts = maxAttempts;
        this.mode = InteractionWindowMode.parse(mode);
        meters.gauge("interaction.window.pending.count", inbox, InteractionEventInbox::pendingCount);
        meters.gauge("interaction.window.oldest.pending.age.ms", inbox, InteractionEventInbox::oldestPendingAgeMs);
        meters.gauge("interaction.window.paused.count", inbox, InteractionEventInbox::pausedCount);
        flushTimer = meters.timer("interaction.window.flush.duration");
        appliedGroups = meters.counter("interaction.window.groups.applied");
        appliedEvents = meters.counter("interaction.window.events.applied");
        failedGroups = meters.counter("interaction.window.groups.failed");
    }

    @Scheduled(fixedDelayString = "${app.interaction.window.flush-interval-ms:200}")
    public void flush() {
        if (mode == InteractionWindowMode.LEGACY) return;
        long started = System.nanoTime();
        try {
            long maxId = inbox.snapshotMaxId();
            if (maxId == 0) return;
            List<Integer> activeShards = inbox.findActiveShards(maxId);
            if (activeShards.isEmpty()) return;
            List<CompletableFuture<Void>> futures = new ArrayList<>(activeShards.size());
            for (int shardId : activeShards) {
                try {
                    futures.add(CompletableFuture.runAsync(() -> flushShardSafely(shardId, maxId), workerExecutor));
                } catch (RejectedExecutionException rejected) {
                    log.warn("互动窗口分片任务提交被拒绝，停止提交后续分片：shardId={} submittedShards={}", shardId, futures.size(), rejected);
                    break;
                }
            }
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        } finally {
            flushTimer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    private void flushShardSafely(int shardId, long maxId) {
        try {
            flushShard(shardId, maxId);
        } catch (RuntimeException failure) {
            log.error("互动窗口分片处理异常：shardId={} snapshotMaxId={}", shardId, maxId, failure);
        }
    }

    private void flushShard(int shardId, long maxId) {
        long started = System.nanoTime();
        ShardFlushSummary summary = lock.withLockWhileOwned(LOCK_PREFIX + shardId, lockTtlSeconds,
                owned -> processWhileOwned(owned, () -> inbox.findPendingDueForShard(shardId, maxId, batchSize), maxId, shardId));
        if (summary == null) {
            log.debug("跳过互动窗口分片：其他实例持有锁 shardId={}", shardId);
            return;
        }
        log.info("互动窗口分片完成：shardId={} snapshotMaxId={} groups={} events={} maxGroupSize={} failedGroups={} durationMs={}",
                shardId, maxId, summary.groups(), summary.events(), summary.maxGroupSize(), summary.failedGroups(), (System.nanoTime() - started) / 1_000_000);
    }

    public boolean flushPost(String postId) {
        if (mode == InteractionWindowMode.LEGACY) return false;
        if (postId == null) {
            flush();
            return true;
        }
        long started = System.nanoTime();
        try {
            int shardId = inbox.shardOf(postId);
            ShardFlushSummary summary = lock.withLockWhileOwned(LOCK_PREFIX + shardId, lockTtlSeconds, owned ->
                    processWhileOwned(owned, () -> inbox.pendingForPost(postId), 0, shardId));
            if (summary == null) log.debug("跳过互动窗口分片：其他实例持有锁 shardId={} postId={}", shardId, postId);
            return inbox.pendingCountForPost(postId) == 0;
        } finally {
            flushTimer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    private ShardFlushSummary processWhileOwned(BooleanSupplier owned, java.util.function.Supplier<List<InteractionEventInbox.WindowEvent>> dueSupplier,
            long maxId, int shardId) {
        int groups = 0, count = 0, maxGroup = 0, failures = 0;
        while (owned.getAsBoolean()) {
            var due = dueSupplier.get();
            if (due.isEmpty()) break;
            var byPost = new LinkedHashMap<String, List<InteractionEventInbox.WindowEvent>>();
            for (var event : due) byPost.computeIfAbsent(event.event().postId(), ignored -> new ArrayList<>()).add(event);
            boolean blockedGroup = false;
            for (var entry : byPost.entrySet()) {
                if (!owned.getAsBoolean()) break;
                if (projection.isPostBlocked(entry.getKey())) { blockedGroup = true; continue; }
                try {
                    projection.applyWindow(entry.getKey(), entry.getValue());
                    groups++;
                    appliedGroups.increment();
                    count += entry.getValue().size();
                    appliedEvents.increment(entry.getValue().size());
                    maxGroup = Math.max(maxGroup, entry.getValue().size());
                } catch (RuntimeException groupFailure) {
                    failures++;
                    failedGroups.increment();
                    for (var event : entry.getValue()) {
                        try {
                            projection.applyWindow(entry.getKey(), List.of(event));
                            count++;
                            appliedEvents.increment();
                        } catch (RuntimeException failure) {
                            int attempts = inbox.attempts(event.inboxId()) + 1;
                            long backoffMs = Math.min(60_000L, 500L << Math.min(attempts - 1, 10));
                            inbox.recordAttempt(event.inboxId(), backoffMs);
                            if (attempts >= maxAttempts) projection.pauseEvent(event.event(), event.inboxId(), failure.getClass().getName());
                            log.error("互动窗口事件失败：operationId={} postId={} attempts={} errorType={}", event.event().eventId(), entry.getKey(), attempts, failure.getClass().getName(), failure);
                            break;
                        }
                    }
                }
            }
            if (blockedGroup || byPost.isEmpty() || failures > 0) break;
        }
        return new ShardFlushSummary(groups, count, maxGroup, failures);
    }

    private record ShardFlushSummary(int groups, int events, int maxGroupSize, int failedGroups) { }
}
