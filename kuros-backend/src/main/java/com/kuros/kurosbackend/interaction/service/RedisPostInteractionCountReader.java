package com.kuros.kurosbackend.interaction.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.kuros.kurosbackend.interaction.event.InteractionKind;
import com.kuros.kurosbackend.interaction.redis.InteractionRedisStore;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import com.kuros.kurosbackend.post.service.PostInteractionCountReader;
import com.kuros.kurosbackend.post.service.PostInteractionCounts;
import com.kuros.kurosbackend.shared.cache.HotKeyDetector;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

@Component
public class RedisPostInteractionCountReader implements PostInteractionCountReader {
    private final InteractionRedisStore redisStore;
    private final CommunityPostRepository postRepository;
    private final HotKeyDetector hotKeyDetector;
    private final Cache<String, Long> hotCountCache;
    private final MeterRegistry meterRegistry;

    public RedisPostInteractionCountReader(InteractionRedisStore redisStore, CommunityPostRepository postRepository) {
        this(redisStore, postRepository, null, null, "none", false, 0, 0);
    }

    @Autowired
    public RedisPostInteractionCountReader(InteractionRedisStore redisStore, CommunityPostRepository postRepository,
                                           ObjectProvider<HotKeyDetector> hotKeyDetectorProvider,
                                           ObjectProvider<MeterRegistry> meterRegistryProvider,
                                           @Value("${spring.cache.type:caffeine}") String cacheType,
                                           @Value("${app.cache.hotspot.enabled:true}") boolean hotspotEnabled,
                                           @Value("${app.cache.hotspot.count-ttl-ms:1500}") long countTtlMs,
                                           @Value("${app.cache.hotspot.count-max-size:512}") long countMaxSize) {
        this.redisStore = redisStore;
        this.postRepository = postRepository;
        boolean cacheEnabled = hotspotEnabled && !"none".equalsIgnoreCase(cacheType);
        this.hotKeyDetector = cacheEnabled && hotKeyDetectorProvider != null ? hotKeyDetectorProvider.getIfAvailable() : null;
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        this.hotCountCache = cacheEnabled && hotKeyDetector != null && countTtlMs > 0 && countMaxSize > 0
                ? Caffeine.newBuilder().expireAfterWrite(countTtlMs, TimeUnit.MILLISECONDS).maximumSize(countMaxSize).build()
                : null;
    }

    @Override
    public PostInteractionCounts readForPost(String postId, LongSupplier likeBaseline, LongSupplier favoriteBaseline) {
        long likeCount = readCount(InteractionKind.LIKE, postId, () -> postRepository.readCommittedLikeCount(postId));
        long favoriteCount = readCount(InteractionKind.FAVORITE, postId, favoriteBaseline);
        return new PostInteractionCounts(likeCount, favoriteCount);
    }

    private long readCount(InteractionKind kind, String postId, LongSupplier baseline) {
        String key = "interaction:count:" + kind.keyPrefix() + ":" + postId;
        if (hotCountCache == null) return redisStore.readCount(kind, postId, baseline);
        hotKeyDetector.observe(key);
        Long cached = hotCountCache.getIfPresent(key);
        if (cached != null) {
            record("cache.hotspot.local.hit");
            return cached;
        }
        record("cache.hotspot.local.miss");
        long value = redisStore.readCount(kind, postId, baseline);
        if (hotKeyDetector.isHot(key)) hotCountCache.put(key, value);
        return value;
    }

    private void record(String name) {
        if (meterRegistry != null) meterRegistry.counter(name, "cache", "interactionCount").increment();
    }
}
