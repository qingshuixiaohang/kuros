package com.kuros.kurosbackend.perf;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.kuros.kurosbackend.TestDatabases;
import com.kuros.kurosbackend.interaction.event.InteractionKind;
import com.kuros.kurosbackend.interaction.redis.InteractionRedisStore;
import com.kuros.kurosbackend.interaction.service.RedisPostInteractionCountReader;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import com.kuros.kurosbackend.shared.cache.CacheNames;
import com.kuros.kurosbackend.shared.cache.HotKeyDetector;
import com.kuros.kurosbackend.shared.cache.TwoLevelCache;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实 Redis 7 + Caffeine 读路径热点治理 A/B 基准（验证 PR #223 HeavyKeeper + 计数本地缓存 + L1 准入 + 热帖软驱逐）。
 *
 * 运行命令：
 * ./mvnw.cmd test -Dtest=HotspotCachePerfBenchmark -Dperf=true
 */
@Tag("integration")
@Tag("perf")
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@EnabledIfSystemProperty(named = "perf", matches = "true")
class HotspotCachePerfBenchmark {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", redis::getHost);
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        r.add("spring.datasource.url", () -> TestDatabases.h2Url("hotspot-perf"));
    }

    @Autowired StringRedisTemplate redisTemplate;
    @Autowired InteractionRedisStore interactionRedisStore;
    @Autowired DistributedLock distributedLock;

    @Test
    void 实测HeavyKeeper热点计数缓存与L1准入及热帖软驱逐效果() throws Exception {
        System.out.println("[PERF] ========================================================================");
        System.out.println("[PERF] 实验 1：二八偏斜计数读（10 篇热帖占 80% + 1,000 篇冷帖占 20%，共 10,000 次 readForPost = 20,000 次计数读）");
        System.out.println("[PERF] ========================================================================");
        runSkewedCountExperiment(false);
        runSkewedCountExperiment(true);

        System.out.println("[PERF] ========================================================================");
        System.out.println("[PERF] 实验 2：爬虫/长尾扫描下的 L1 准入保护（L1 容量 200，10 篇热帖 + 1,500 篇冷帖交错读取共 4,000 次）");
        System.out.println("[PERF] ========================================================================");
        runL1AdmissionExperiment(false);
        runL1AdmissionExperiment(true);

        System.out.println("[PERF] ========================================================================");
        System.out.println("[PERF] 实验 3：热帖「边看边评」防穿刺（4 并发读共 2,000 次 + 每 40ms 模拟发评论）+ 审核硬驱逐 0ms 校验");
        System.out.println("[PERF] ========================================================================");
        runSoftEvictExperiment(false);
        runSoftEvictExperiment(true);
    }

    private void runSkewedCountExperiment(boolean hotspotEnabled) {
        flushRedis();
        List<String> hotPosts = rangeIds("hot-", 10);
        List<String> coldPosts = rangeIds("cold-", 1000);
        // 预先写入 Redis 计数键（模拟稳态热读）
        for (String id : hotPosts) {
            redisTemplate.opsForValue().set("interaction:count:like:" + id, "9999");
            redisTemplate.opsForValue().set("interaction:count:favorite:" + id, "3333");
        }
        for (String id : coldPosts) {
            redisTemplate.opsForValue().set("interaction:count:like:" + id, "5");
            redisTemplate.opsForValue().set("interaction:count:favorite:" + id, "1");
        }

        // 构造确定性 80/20 访问序列（共 10,000 次）
        Random rng = new Random(42L);
        List<String> workload = new ArrayList<>(10_000);
        for (int i = 0; i < 10_000; i++) {
            if (rng.nextInt(100) < 80) {
                workload.add(hotPosts.get(rng.nextInt(hotPosts.size())));
            } else {
                workload.add(coldPosts.get(rng.nextInt(coldPosts.size())));
            }
        }

        CommunityPostRepository repo = mock(CommunityPostRepository.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        HotKeyDetector detector = new HotKeyDetector(hotspotEnabled, 4, 1024, 1.08, 100, 30, 0, "");
        RedisPostInteractionCountReader reader = new RedisPostInteractionCountReader(
                interactionRedisStore, repo, provider(detector), provider(meters),
                "caffeine", hotspotEnabled, 5_000, 512);

        long[] latenciesUs = new long[workload.size()];
        long redisBefore = redisCommands();
        long started = System.nanoTime();
        for (int i = 0; i < workload.size(); i++) {
            String postId = workload.get(i);
            long t0 = System.nanoTime();
            var counts = reader.readForPost(postId, () -> 0L, () -> 0L);
            latenciesUs[i] = (System.nanoTime() - t0) / 1_000;
            assertThat(counts.likeCount()).isGreaterThan(0L);
        }
        long wallMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        long redisDelta = redisCommands() - redisBefore;
        Arrays.sort(latenciesUs);
        double localHits = counter(meters, "cache.hotspot.local.hit", "interactionCount");
        double localMisses = counter(meters, "cache.hotspot.local.miss", "interactionCount");

        System.out.printf("[PERF] CountReader %-12s | wall=%5dms | redisCmds=%6d | detectedHot=%2d | localHit=%5.0f | localMiss=%5.0f | p50=%4dus | p95=%4dus | p99=%4dus%n",
                hotspotEnabled ? "GOVERNED" : "BASELINE",
                wallMs, redisDelta, detector.currentHotKeys().size(), localHits, localMisses,
                latenciesUs[5000], latenciesUs[9500], latenciesUs[9900]);
        if (hotspotEnabled) {
            assertThat(detector.currentHotKeys().size()).isGreaterThanOrEqualTo(20); // 10 帖 × (like + favorite)
            assertThat(localHits).isGreaterThan(14_000); // 80% 热流量绝大部分命中本地
        }
        detector.close();
    }

    private void runL1AdmissionExperiment(boolean admissionEnabled) {
        flushRedis();
        List<String> hotPosts = rangeIds("hot-", 10);
        List<String> coldPosts = rangeIds("cold-", 1500);

        CaffeineCacheManager l1Manager = new CaffeineCacheManager(CacheNames.POST_DETAIL);
        l1Manager.setCaffeine(Caffeine.newBuilder().maximumSize(200).expireAfterWrite(60, TimeUnit.SECONDS));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        HotKeyDetector detector = new HotKeyDetector(true, 4, 1024, 1.08, 100, 15, 0, "");

        TwoLevelCache cache = new TwoLevelCache(
                provider(l1Manager), redisTemplate, distributedLock,
                "caffeine", 120, 30, 3, 3, 20, 604800, 20,
                provider(detector), provider(meters), admissionEnabled, false, 1500);

        // 预先在 L2 建立所有热帖与冷帖的版本键与内容
        for (String id : hotPosts) {
            cache.evict(CacheNames.POST_DETAIL, id);
            cache.get(CacheNames.POST_DETAIL, id, String.class, () -> "body-" + id);
        }
        for (String id : coldPosts) {
            cache.evict(CacheNames.POST_DETAIL, id);
            cache.get(CacheNames.POST_DETAIL, id, String.class, () -> "body-" + id);
        }
        // 热帖预热进入 HeavyKeeper 热点榜
        for (int r = 0; r < 20; r++) {
            for (String id : hotPosts) {
                cache.get(CacheNames.POST_DETAIL, id, String.class, () -> "body-" + id);
            }
        }

        // 模拟真实突发爬虫扫库：先一次性扫描 1,500 篇冷帖冲刷 L1，再集中读取 10 篇热帖（重复 5 轮）
        long[] hotLatenciesUs = new long[500];
        int latIdx = 0;
        long hotRedisCmds = 0;
        long started = System.nanoTime();
        for (int round = 0; round < 5; round++) {
            for (int c = round * 300; c < (round + 1) * 300; c++) {
                String coldId = coldPosts.get(c);
                cache.get(CacheNames.POST_DETAIL, coldId, String.class, () -> "body-" + coldId);
            }
            // 仅在整段热帖读取前后各采一次 INFO stats（避免把 INFO stats 自身算进热读命令数！）
            long rb = redisCommands();
            for (int r = 0; r < 10; r++) {
                for (String hotId : hotPosts) {
                    long t0 = System.nanoTime();
                    String val = cache.get(CacheNames.POST_DETAIL, hotId, String.class, () -> "body-" + hotId);
                    hotLatenciesUs[latIdx++] = (System.nanoTime() - t0) / 1_000;
                    assertThat(val).isEqualTo("body-" + hotId);
                }
            }
            hotRedisCmds += Math.max(0, (redisCommands() - rb) - 1);
        }
        long wallMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        Arrays.sort(hotLatenciesUs);
        double admitted = counter(meters, "cache.hotspot.l1.admitted", CacheNames.POST_DETAIL);
        double rejected = counter(meters, "cache.hotspot.l1.rejected", CacheNames.POST_DETAIL);

        System.out.printf("[PERF] L1Admission %-12s | wall=%5dms | hotReadRedisCmds=%5d | l1Admitted=%5.0f | l1Rejected=%5.0f | hotP50=%4dus | hotP95=%4dus | hotP99=%4dus%n",
                admissionEnabled ? "GOVERNED" : "BASELINE",
                wallMs, hotRedisCmds, admitted, rejected,
                hotLatenciesUs[hotLatenciesUs.length / 2],
                hotLatenciesUs[(int) (hotLatenciesUs.length * 0.95)],
                hotLatenciesUs[(int) (hotLatenciesUs.length * 0.99)]);
        if (admissionEnabled) {
            assertThat(rejected).isGreaterThan(1000);
        }
        detector.close();
    }

    private void runSoftEvictExperiment(boolean softEvictEnabled) throws Exception {
        flushRedis();
        String hotPost = "viral-post-1";
        CaffeineCacheManager l1Manager = new CaffeineCacheManager(CacheNames.POST_DETAIL);
        l1Manager.setCaffeine(Caffeine.newBuilder().maximumSize(200).expireAfterWrite(60, TimeUnit.SECONDS));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        HotKeyDetector detector = new HotKeyDetector(true, 4, 1024, 1.08, 100, 10, 0,
                CacheNames.POST_DETAIL + ":" + hotPost);

        TwoLevelCache cache = new TwoLevelCache(
                provider(l1Manager), redisTemplate, distributedLock,
                "caffeine", 120, 30, 3, 5, 20, 604800, 20,
                provider(detector), provider(meters), false, softEvictEnabled, 1500);

        AtomicReference<String> dbState = new AtomicReference<>("v1");
        AtomicInteger dbLoads = new AtomicInteger();

        // 建基线并灌热缓存
        cache.evict(CacheNames.POST_DETAIL, hotPost);
        cache.get(CacheNames.POST_DETAIL, hotPost, String.class, dbState::get);

        long redisBefore = redisCommands();
        int readerThreads = 4;
        int readsPerThread = 500;
        AtomicBoolean stopWriter = new AtomicBoolean(false);
        ExecutorService pool = Executors.newFixedThreadPool(readerThreads + 1);
        long[] allLatencies = new long[readerThreads * readsPerThread];
        try {
            CountDownLatch start = new CountDownLatch(1);
            // 写线程：每 40ms 模拟一次热帖新评论触发缓存失效
            Future<Integer> writer = pool.submit(() -> {
                start.await();
                int comments = 0;
                while (!stopWriter.get()) {
                    dbState.set("v" + (++comments + 1));
                    cache.evictSoftIfHot(CacheNames.POST_DETAIL, hotPost);
                    Thread.sleep(40);
                }
                return comments;
            });

            List<Future<long[]>> readers = new ArrayList<>();
            for (int t = 0; t < readerThreads; t++) {
                readers.add(pool.submit(() -> {
                    start.await();
                    long[] lat = new long[readsPerThread];
                    for (int i = 0; i < readsPerThread; i++) {
                        long t0 = System.nanoTime();
                        String v = cache.get(CacheNames.POST_DETAIL, hotPost, String.class, () -> {
                            dbLoads.incrementAndGet();
                            return dbState.get();
                        });
                        lat[i] = (System.nanoTime() - t0) / 1_000;
                        assertThat(v).isNotNull();
                        Thread.sleep(1); // 展开 ~500ms+ 窗口覆盖多次评论写
                    }
                    return lat;
                }));
            }
            long started = System.nanoTime();
            start.countDown();
            int offset = 0;
            for (Future<long[]> f : readers) {
                long[] part = f.get(30, TimeUnit.SECONDS);
                System.arraycopy(part, 0, allLatencies, offset, part.length);
                offset += part.length;
            }
            stopWriter.set(true);
            int commentsWritten = writer.get(10, TimeUnit.SECONDS);
            long wallMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
            long redisDelta = redisCommands() - redisBefore;
            Arrays.sort(allLatencies);

            // 审核/删帖强一致红线验证：硬 evict 后立刻读必须 0ms 穿透拿到 null，绝不返回旧内容
            dbState.set(null);
            cache.evict(CacheNames.POST_DETAIL, hotPost);
            String afterHardDelete = cache.get(CacheNames.POST_DETAIL, hotPost, String.class, dbState::get);
            assertThat(afterHardDelete).isNull();

            System.out.printf("[PERF] SoftEvict   %-12s | wall=%5dms | comments=%2d | dbLoads=%4d | redisCmds=%5d | softHits=%4.0f | softEvicts=%2.0f | p50=%4dus | p95=%4dus | p99=%4dus | hardEvict0ms=OK%n",
                    softEvictEnabled ? "GOVERNED" : "BASELINE",
                    wallMs, commentsWritten, dbLoads.get(), redisDelta,
                    counter(meters, "cache.hotspot.local.hit", CacheNames.POST_DETAIL),
                    counter(meters, "cache.hotspot.soft.evict", CacheNames.POST_DETAIL),
                    allLatencies[allLatencies.length / 2],
                    allLatencies[(int) (allLatencies.length * 0.95)],
                    allLatencies[(int) (allLatencies.length * 0.99)]);
        } finally {
            pool.shutdownNow();
            detector.close();
        }
    }

    private void flushRedis() {
        Objects.requireNonNull(redisTemplate.getConnectionFactory()).getConnection().serverCommands().flushDb();
    }

    private long redisCommands() {
        Properties info = redisTemplate.execute((RedisConnection conn) -> conn.serverCommands().info("stats"));
        if (info == null || info.getProperty("total_commands_processed") == null) return 0L;
        return Long.parseLong(info.getProperty("total_commands_processed"));
    }

    private static List<String> rangeIds(String prefix, int count) {
        List<String> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) list.add(prefix + i);
        return list;
    }

    private static double counter(MeterRegistry registry, String name, String cacheTag) {
        var found = registry.find(name).tag("cache", cacheTag).counter();
        return found == null ? 0.0 : found.count();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }
}
