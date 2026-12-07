package com.kuros.kurosbackend.shared.cache;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.DoubleSupplier;

@Component
public class HotKeyDetector implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(HotKeyDetector.class);

    private final boolean enabled;
    private final int depth;
    private final int width;
    private final int topK;
    private final int threshold;
    private final double decayBase;
    private final AtomicLongArray counters;
    private final double[] decayProbs = new double[256];
    private final DoubleSupplier randomSupplier;
    private final Set<String> whitelist;
    private final ScheduledExecutorService scheduler;
    private final Map<String, Integer> tracked = new HashMap<>();
    private final PriorityQueue<Entry> minHeap = new PriorityQueue<>(Comparator.comparingInt(Entry::count));
    private volatile Set<String> hotKeysSnapshot = Set.of();

    @Autowired
    public HotKeyDetector(
            @Value("${app.cache.hotspot.enabled:true}") boolean enabled,
            @Value("${app.cache.hotspot.depth:4}") int depth,
            @Value("${app.cache.hotspot.width:1024}") int width,
            @Value("${app.cache.hotspot.decay-base:1.08}") double decayBase,
            @Value("${app.cache.hotspot.top-k:100}") int topK,
            @Value("${app.cache.hotspot.threshold:50}") int threshold,
            @Value("${app.cache.hotspot.decay-interval-ms:1000}") long decayIntervalMs,
            @Value("${app.cache.hotspot.whitelist:}") String whitelist,
            @Value("${spring.cache.type:caffeine}") String cacheType,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this(enabled && !"none".equalsIgnoreCase(cacheType), depth, width, decayBase, topK, threshold,
                decayIntervalMs, whitelist, () -> ThreadLocalRandom.current().nextDouble());
        MeterRegistry registry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        if (registry != null) {
            registry.gauge("cache.hotspot.detected.count", this, detector -> detector.currentHotKeys().size());
        }
    }

    public HotKeyDetector(boolean enabled, int depth, int width, double decayBase, int topK,
                           int threshold, long decayIntervalMs, String whitelist) {
        this(enabled, depth, width, decayBase, topK, threshold, decayIntervalMs, whitelist,
                () -> ThreadLocalRandom.current().nextDouble());
    }

    HotKeyDetector(boolean enabled, int depth, int width, double decayBase, int topK,
                    int threshold, long decayIntervalMs, String whitelist, DoubleSupplier randomSupplier) {
        if (depth < 1 || width < 1 || !Double.isFinite(decayBase) || decayBase <= 1.0
                || topK < 1 || threshold < 1 || decayIntervalMs < 0) {
            throw new IllegalArgumentException("Invalid hotspot detector configuration");
        }
        this.enabled = enabled;
        this.depth = depth;
        this.width = width;
        this.decayBase = decayBase;
        this.topK = topK;
        this.threshold = threshold;
        this.randomSupplier = randomSupplier == null
                ? () -> ThreadLocalRandom.current().nextDouble()
                : randomSupplier;
        this.counters = new AtomicLongArray(Math.multiplyExact(depth, width));
        this.whitelist = parseWhitelist(whitelist);
        for (int i = 0; i < decayProbs.length; i++) decayProbs[i] = Math.pow(decayBase, -i);
        if (enabled && decayIntervalMs > 0) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "hotkey-detector-decay");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.scheduleAtFixedRate(() -> {
                try {
                    decay();
                } catch (RuntimeException e) {
                    log.warn("热点检测定时衰减失败", e);
                }
            }, decayIntervalMs, decayIntervalMs, TimeUnit.MILLISECONDS);
        } else {
            scheduler = null;
        }
    }

    public int observe(String key) {
        if (!enabled || key == null) return 0;
        int estimate = 0;
        long base = 0x9e3779b97f4a7c15L;
        for (int i = 0; i < key.length(); i++) base = mix64(base ^ key.charAt(i));
        for (int row = 0; row < depth; row++) {
            long hash = mix64(base + 0x9e3779b97f4a7c15L * (row + 1));
            int bucket = (int) ((hash & Long.MAX_VALUE) % width);
            int fingerprint = (int) (hash >>> 32);
            if (fingerprint == 0) fingerprint = 1;
            int index = row * width + bucket;
            while (true) {
                long old = counters.get(index);
                int oldCount = (int) old;
                int oldFingerprint = (int) (old >>> 32);
                long update;
                int count;
                int keyEstimate;
                if (oldCount == 0 || oldFingerprint == fingerprint) {
                    count = oldCount == Integer.MAX_VALUE ? Integer.MAX_VALUE : oldCount + 1;
                    keyEstimate = count;
                    update = pack(fingerprint, count);
                } else if (randomSupplier.getAsDouble() < probability(oldCount)) {
                    count = oldCount - 1;
                    if (count == 0) {
                        count = 1;
                        keyEstimate = 1;
                        update = pack(fingerprint, count);
                    } else {
                        keyEstimate = 0;
                        update = pack(oldFingerprint, count);
                    }
                } else {
                    keyEstimate = 0;
                    update = old;
                }
                if (update == old || counters.compareAndSet(index, old, update)) {
                    estimate = Math.max(estimate, keyEstimate);
                    break;
                }
            }
        }
        if (estimate >= threshold) updateTopK(key, estimate);
        return estimate;
    }

    public boolean isHot(String key) {
        return enabled && key != null && (whitelist.contains(key) || hotKeysSnapshot.contains(key));
    }

    public Set<String> currentHotKeys() { return hotKeysSnapshot; }
    public Set<String> whitelist() { return whitelist; }

    public void decay() {
        for (int i = 0; i < counters.length(); i++) {
            while (true) {
                long old = counters.get(i);
                int count = (int) old;
                if (count == 0) break;
                int decayed = count >>> 1;
                long update = decayed == 0 ? 0 : pack((int) (old >>> 32), decayed);
                if (counters.compareAndSet(i, old, update)) break;
            }
        }
        synchronized (this) {
            Map<String, Integer> decayed = new HashMap<>();
            tracked.forEach((key, count) -> {
                int next = count >>> 1;
                if (next >= threshold) decayed.put(key, next);
            });
            tracked.clear();
            minHeap.clear();
            decayed.entrySet().stream().sorted(Map.Entry.comparingByValue()).forEach(entry -> addTracked(entry.getKey(), entry.getValue()));
            publishSnapshot();
        }
    }

    private void updateTopK(String key, int count) {
        synchronized (this) {
            Integer old = tracked.get(key);
            if (old != null) {
                if (count > old) {
                    tracked.put(key, count);
                    discardStaleHeapHeads();
                }
                return;
            }
            discardStaleHeapHeads();
            if (tracked.size() == topK && minHeap.peek().count() >= count) return;
            if (tracked.size() == topK) {
                String evictedKey = minHeap.poll().key();
                tracked.remove(evictedKey);
                minHeap.removeIf(entry -> entry.key().equals(evictedKey));
            }
            tracked.put(key, count);
            minHeap.add(new Entry(key, count));
            publishSnapshot();
        }
    }

    private void addTracked(String key, int count) {
        tracked.put(key, count);
        minHeap.add(new Entry(key, count));
    }

    private void discardStaleHeapHeads() {
        while (!minHeap.isEmpty()) {
            Entry head = minHeap.peek();
            Integer currentCount = tracked.get(head.key());
            if (currentCount != null && currentCount == head.count()) return;
            minHeap.poll();
            if (currentCount != null) minHeap.add(new Entry(head.key(), currentCount));
        }
    }
    private void publishSnapshot() {
        hotKeysSnapshot = Set.copyOf(tracked.keySet());
    }

    private double probability(int count) { return count < decayProbs.length ? decayProbs[count] : Math.pow(decayBase, -count); }
    private static long pack(int fingerprint, int count) { return ((long) fingerprint << 32) | (count & 0xffffffffL); }
    private static long mix64(long value) {
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }
    private static Set<String> parseWhitelist(String value) {
        if (value == null || value.isBlank()) return Set.of();
        Set<String> keys = new HashSet<>();
        Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(keys::add);
        return Set.copyOf(keys);
    }

    @PreDestroy
    @Override
    public void close() { if (scheduler != null) scheduler.shutdownNow(); }

    private record Entry(String key, int count) { }
}
