package com.kuros.kurosbackend.interaction.service;

import com.kuros.kurosbackend.interaction.event.InteractionKind;
import com.kuros.kurosbackend.interaction.redis.InteractionRedisStore;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import com.kuros.kurosbackend.post.service.PostInteractionCounts;
import com.kuros.kurosbackend.shared.cache.HotKeyDetector;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;

class RedisPostInteractionCountReaderTest {

    @Test
    void returnsLiveRedisCountsWithoutEvaluatingDatabaseBaselines() {
        TestInteractionRedisStore redisStore = new TestInteractionRedisStore();
        redisStore.liveCounts.put(InteractionKind.LIKE, 12L);
        redisStore.liveCounts.put(InteractionKind.FAVORITE, 3L);
        var likes = org.mockito.Mockito.mock(CommunityPostRepository.class);
        RedisPostInteractionCountReader reader = new RedisPostInteractionCountReader(redisStore, likes);
        AtomicInteger baselineReads = new AtomicInteger();

        PostInteractionCounts counts = reader.readForPost("post-1", baselineReads::incrementAndGet,
                baselineReads::incrementAndGet);

        assertThat(counts).isEqualTo(new PostInteractionCounts(12L, 3L));
        assertThat(baselineReads).hasValue(0);
        assertThat(redisStore.kinds).containsExactly(InteractionKind.LIKE, InteractionKind.FAVORITE);
        assertThat(redisStore.postIds).containsExactly("post-1", "post-1");
    }

    @Test
    void redis未命中时点赞读取已提交计数而收藏使用调用方基线() {
        TestInteractionRedisStore redisStore = new TestInteractionRedisStore();
        var likes = org.mockito.Mockito.mock(CommunityPostRepository.class);
        org.mockito.Mockito.when(likes.readCommittedLikeCount("post-2")).thenReturn(21L);
        RedisPostInteractionCountReader reader = new RedisPostInteractionCountReader(redisStore, likes);

        PostInteractionCounts counts = reader.readForPost("post-2", () -> 999L, () -> 5L);

        assertThat(counts).isEqualTo(new PostInteractionCounts(21L, 5L));
        assertThat(redisStore.kinds).containsExactly(InteractionKind.LIKE, InteractionKind.FAVORITE);
        assertThat(redisStore.postIds).containsExactly("post-2", "post-2");
    }

    @Test
    void cachesWhitelistedInteractionCountsButNeverCachesColdKeys() {
        TestInteractionRedisStore redisStore = new TestInteractionRedisStore();
        redisStore.liveCounts.put(InteractionKind.LIKE, 7L);
        redisStore.liveCounts.put(InteractionKind.FAVORITE, 2L);
        var postRepository = org.mockito.Mockito.mock(CommunityPostRepository.class);
        var detector = new HotKeyDetector(true, 2, 128, 1.08, 10, 2, 0,
                "interaction:count:like:hot,interaction:count:favorite:hot");
        var detectorProvider = provider(detector);
        var meterProvider = RedisPostInteractionCountReaderTest.<MeterRegistry>provider(null);
        RedisPostInteractionCountReader reader = new RedisPostInteractionCountReader(redisStore, postRepository,
                detectorProvider, meterProvider, "caffeine", true, 10_000, 10);

        reader.readForPost("hot", () -> 0L, () -> 0L);
        int afterFirstHotRead = redisStore.kinds.size();
        reader.readForPost("hot", () -> 0L, () -> 0L);
        assertThat(redisStore.kinds).hasSize(afterFirstHotRead);

        reader.readForPost("cold", () -> 0L, () -> 0L);
        int afterFirstColdRead = redisStore.kinds.size();
        reader.readForPost("cold", () -> 0L, () -> 0L);
        assertThat(redisStore.kinds).hasSize(afterFirstColdRead + 2);
        detector.close();
    }

    @Test
    void cacheTypeNoneBypassesHotCountCaching() {
        TestInteractionRedisStore redisStore = new TestInteractionRedisStore();
        var postRepository = org.mockito.Mockito.mock(CommunityPostRepository.class);
        var detector = new HotKeyDetector(true, 2, 128, 1.08, 10, 1, 0, "");
        var detectorProvider = provider(detector);
        var meterProvider = RedisPostInteractionCountReaderTest.<MeterRegistry>provider(null);
        RedisPostInteractionCountReader reader = new RedisPostInteractionCountReader(redisStore, postRepository,
                detectorProvider, meterProvider, "none", true, 10_000, 10);

        reader.readForPost("hot", () -> 0L, () -> 0L);
        reader.readForPost("hot", () -> 0L, () -> 0L);
        assertThat(redisStore.kinds).hasSize(4);
        detector.close();
    }

    @Test
    void hotspotDisabledBypassesLocalCacheEvenWhenSpringCacheIsCaffeine() {
        TestInteractionRedisStore redisStore = new TestInteractionRedisStore();
        var postRepository = org.mockito.Mockito.mock(CommunityPostRepository.class);
        var detector = new HotKeyDetector(true, 2, 128, 1.08, 10, 1, 0, "");
        RedisPostInteractionCountReader reader = new RedisPostInteractionCountReader(redisStore, postRepository,
                provider(detector), RedisPostInteractionCountReaderTest.<MeterRegistry>provider(null),
                "caffeine", false, 10_000, 10);

        reader.readForPost("hot", () -> 0L, () -> 0L);
        reader.readForPost("hot", () -> 0L, () -> 0L);
        assertThat(redisStore.kinds).hasSize(4);
        detector.close();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = (ObjectProvider<T>) org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static final class TestInteractionRedisStore extends InteractionRedisStore {

        private final Map<InteractionKind, Long> liveCounts = new EnumMap<>(InteractionKind.class);
        private final List<InteractionKind> kinds = new ArrayList<>();
        private final List<String> postIds = new ArrayList<>();

        private TestInteractionRedisStore() {
            super(null, 86_400);
        }

        @Override
        public long readCount(InteractionKind kind, String postId, LongSupplier dbBaseline) {
            kinds.add(kind);
            postIds.add(postId);
            return liveCounts.containsKey(kind) ? liveCounts.get(kind) : dbBaseline.getAsLong();
        }
    }
}
