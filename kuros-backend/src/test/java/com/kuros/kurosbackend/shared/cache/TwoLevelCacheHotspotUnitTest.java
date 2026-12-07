package com.kuros.kurosbackend.shared.cache;

import com.kuros.kurosbackend.shared.lock.DistributedLock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TwoLevelCacheHotspotUnitTest {
    @Test
    void l1AdmissionOnlyStoresHotKeys() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn("\"cached\"");
        CaffeineCacheManager manager = new CaffeineCacheManager();
        HotKeyDetector detector = new HotKeyDetector(true, 2, 128, 1.08, 10, 3, 0, "postDetail:hot", () -> 0.0);
        TwoLevelCache cache = new TwoLevelCache(provider(manager), redis, mock(DistributedLock.class), "caffeine",
                60, 30, 3, 0, 0, 3600, 20, provider(detector), provider(null), true, false, 1500);

        assertThat(cache.get(CacheNames.POST_DETAIL, "cold", String.class, () -> "db")).isEqualTo("cached");
        assertThat(manager.getCache(CacheNames.POST_DETAIL).get("cold")).isNull();
        assertThat(cache.get(CacheNames.POST_DETAIL, "hot", String.class, () -> "db")).isEqualTo("cached");
        assertThat(manager.getCache(CacheNames.POST_DETAIL).get("hot").get()).isEqualTo("cached");
        detector.close();
    }

    @Test
    void softEvictionKeepsOnlyBoundedLocalWindowAndHardEvictionClearsIt() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn("\"cached\"").thenReturn(null);
        CaffeineCacheManager manager = new CaffeineCacheManager();
        HotKeyDetector detector = new HotKeyDetector(true, 2, 128, 1.08, 10, 3, 0, "postDetail:hot", () -> 0.0);
        TwoLevelCache cache = new TwoLevelCache(provider(manager), redis, mock(DistributedLock.class), "caffeine",
                60, 30, 3, 0, 0, 3600, 20, provider(detector), provider(null), false, true, 1500);

        assertThat(cache.get(CacheNames.POST_DETAIL, "hot", String.class, () -> "db")).isEqualTo("cached");
        cache.evictSoftIfHot(CacheNames.POST_DETAIL, "hot");
        assertThat(cache.get(CacheNames.POST_DETAIL, "hot", String.class, () -> "unexpected")).isEqualTo("cached");
        verify(redis, never()).convertAndSend(anyString(), anyString());

        cache.evict(CacheNames.POST_DETAIL, "hot");
        assertThat(cache.get(CacheNames.POST_DETAIL, "hot", String.class, () -> "fresh")).isEqualTo("fresh");
        verify(redis, times(1)).convertAndSend(anyString(), anyString());
        detector.close();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = (ObjectProvider<T>) mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
