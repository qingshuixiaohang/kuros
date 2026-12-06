package com.kuros.kurosbackend.interaction.service;

import com.kuros.kurosbackend.shared.lock.DistributedLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;

@Component
@ConditionalOnProperty(name = "app.interaction.async.enabled", havingValue = "true")
public class InteractionWindowAggregator {
    private static final Logger log = LoggerFactory.getLogger(InteractionWindowAggregator.class);
    private static final String LOCK_KEY = "lock:interaction-window-aggregator";
    private final InteractionEventInbox inbox;
    private final InteractionProjectionService projection;
    private final DistributedLock lock;
    private final int batchSize;
    private final int lockTtlSeconds;
    private final int maxAttempts;
    private final com.kuros.kurosbackend.interaction.event.InteractionWindowMode mode;
    private final io.micrometer.core.instrument.Timer flushTimer;
    private final io.micrometer.core.instrument.Counter appliedGroups, appliedEvents, failedGroups;

    public InteractionWindowAggregator(InteractionEventInbox inbox, InteractionProjectionService projection, DistributedLock lock,
            @Value("${app.interaction.window.batch-size:500}") int batchSize,
            @Value("${app.interaction.window.lock-ttl-seconds:30}") int lockTtlSeconds,
            @Value("${app.interaction.window.max-attempts:3}") int maxAttempts,
            @Value("${app.interaction.window.mode:legacy}") String mode,
            io.micrometer.core.instrument.MeterRegistry meters) {
        this.inbox = inbox;
        this.projection = projection;
        this.lock = lock;
        this.batchSize = batchSize;
        this.lockTtlSeconds = lockTtlSeconds;
        this.maxAttempts = maxAttempts;
        this.mode = com.kuros.kurosbackend.interaction.event.InteractionWindowMode.parse(mode);
        meters.gauge("interaction.window.pending.count", inbox, InteractionEventInbox::pendingCount);
        meters.gauge("interaction.window.oldest.pending.age.ms", inbox, InteractionEventInbox::oldestPendingAgeMs);
        meters.gauge("interaction.window.paused.count", inbox, InteractionEventInbox::pausedCount);
        flushTimer = meters.timer("interaction.window.flush.duration");
        appliedGroups = meters.counter("interaction.window.groups.applied");
        appliedEvents = meters.counter("interaction.window.events.applied");
        failedGroups = meters.counter("interaction.window.groups.failed");
    }

    @Scheduled(fixedDelayString = "${app.interaction.window.flush-interval-ms:200}")
    public void flush() { if (mode != com.kuros.kurosbackend.interaction.event.InteractionWindowMode.LEGACY) flushPost(null); }

    public boolean flushPost(String postId) {
        if (mode == com.kuros.kurosbackend.interaction.event.InteractionWindowMode.LEGACY) return false;
        long started = System.nanoTime();
        Boolean completed = lock.withLockWhileOwned(LOCK_KEY, lockTtlSeconds, owned -> {
            long maxId = inbox.snapshotMaxId();
            int groups = 0, count = 0, maxGroup = 0, failures = 0;
            while (owned.getAsBoolean()) {
                var due = postId == null ? inbox.findPendingDueAfterId(maxId, batchSize) : inbox.pendingForPost(postId);
                if (due.isEmpty()) break;
                var byPost = new LinkedHashMap<String, java.util.List<InteractionEventInbox.WindowEvent>>();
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
                                projection.applyWindow(entry.getKey(), java.util.List.of(event));
                                count++;
                                appliedEvents.increment();
                            } catch (RuntimeException failure) {
                                int attempts = inbox.attempts(event.inboxId()) + 1;
                                long backoffMs = Math.min(60_000L, 500L << Math.min(attempts - 1, 10));
                                inbox.recordAttempt(event.inboxId(), backoffMs);
                                if (attempts >= maxAttempts) {
                                    projection.pauseEvent(event.event(), event.inboxId(), failure.getClass().getName());
                                }
                                log.error("互动窗口事件失败：operationId={} postId={} attempts={} errorType={}", event.event().eventId(), entry.getKey(), attempts, failure.getClass().getName(), failure);
                                break;
                            }
                        }
                    }
                }
                if (blockedGroup) break;
                if (byPost.isEmpty()) break;
                // 每组失败时保留 PENDING，结束本轮避免同一批次空转。
                if (failures > 0) break;
            }
            log.info("互动窗口完成：snapshotMaxId={} groups={} events={} maxGroupSize={} failedGroups={} durationMs={}",
                    maxId, groups, count, maxGroup, failures, (System.nanoTime() - started) / 1_000_000);
            return true;
        });
        if (completed == null) log.debug("跳过互动窗口：其他实例持有锁");
        flushTimer.record(System.nanoTime() - started, java.util.concurrent.TimeUnit.NANOSECONDS);
        return postId == null || inbox.pendingCountForPost(postId) == 0;
    }
}
