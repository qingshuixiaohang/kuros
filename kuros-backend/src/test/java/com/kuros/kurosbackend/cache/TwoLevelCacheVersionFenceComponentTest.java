package com.kuros.kurosbackend.cache;

import com.kuros.kurosbackend.post.api.PostDetailContent;
import com.kuros.kurosbackend.post.domain.PostType;
import com.kuros.kurosbackend.shared.cache.CacheNames;
import com.kuros.kurosbackend.shared.cache.TwoLevelCache;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import com.kuros.kurosbackend.user.api.PublicProfileResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * 帖子详情缓存版本栅栏的组件级回归测试（Issue #205 / #202 规格）。
 *
 * 复现的缺陷：读请求在事务提交前的失效之前已开始回源，提交后失效（版本前进 + 内容键删除）
 * 发生之后，该请求才恢复执行回填——若无版本校验，旧快照会被装回 L1/L2，后续请求长期读到旧值。
 *
 * 这里直接测 {@link TwoLevelCache} 公共接口（get / evict），用真实 Redis（Testcontainers）
 * 与可控 loader 制造「旧回源 → 提交后失效 → 恢复回填」的确定性交错，断言外部可见行为：
 * 返回值照常，但旧内容与旧空值哨兵绝不进入 L1/L2。
 *
 * 版本键与降级标记的键名契约（与 redis-version-lifecycle.md 方案一致）：
 * - 内容键 cache:postDetail:{key}，版本键 cache:postDetail:{key}:version，
 *   失效 Lua 原子 INCR + EXPIRE(版本TTL) + DEL；
 * - 回填 Lua 条件写：版本键缺失/不匹配 → 异常，降级查库且不回填；
 * - 异常期间用短 TTL 降级标记 cache:postDetail:{key}:degraded 限制异常协调尝试频率。
 */
@Tag("integration")
@Testcontainers
class TwoLevelCacheVersionFenceComponentTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static final long VERSION_TTL_SECONDS = 600;
    private static final long DEGRADED_TTL_SECONDS = 3;

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redisTemplate;
    private CacheManager l1;

    @BeforeEach
    void setUp() {
        connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)));
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
        Objects.requireNonNull(redisTemplate.getConnectionFactory())
                .getConnection().serverCommands().flushDb();
        l1 = new ConcurrentMapCacheManager(CacheNames.POST_DETAIL, CacheNames.PUBLIC_PROFILE);
    }

    @AfterEach
    void tearDown() {
        connectionFactory.destroy();
    }

    private TwoLevelCache cacheWith(StringRedisTemplate template) {
        @SuppressWarnings("unchecked")
        ObjectProvider<CacheManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(l1);
        return new TwoLevelCache(provider, template, new DistributedLock(template),
                "caffeine", 60, 30, 3, 3, 50, VERSION_TTL_SECONDS, DEGRADED_TTL_SECONDS);
    }

    private TwoLevelCache cache() {
        return cacheWith(redisTemplate);
    }

    @Test
    void 提交后失效的旧内容回填被拒绝且不进入任何缓存层() throws Exception {
        String key = "post-fence-stale-content";
        TwoLevelCache cache = cache();
        PostDetailContent old = content(key, "失效前标题");
        // 预热：先建立版本基线（失效一次），再读入 L1 + L2——版本匹配，属正常回填
        cache.evict(CacheNames.POST_DETAIL, key);
        assertThat(cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> old)).isSameAs(old);
        assertThat(redisTemplate.opsForValue().get(l2Key(key))).contains("失效前标题");
        // 清掉 L1 + L2，只保留版本基线，让下面的旧读必须走 L1-miss → L2-miss → 重建路径，真正进入版本栅栏的回填分支
        l1.getCache(CacheNames.POST_DETAIL).evict(key);
        redisTemplate.delete(l2Key(key));
        assertThat(l1Value(key)).isNull();
        assertThat(redisTemplate.hasKey(l2Key(key))).isFalse();
        assertThat(redisTemplate.hasKey(versionKey(key))).isTrue();

        // 确定性交错：旧读请求在记录版本后、回填前暂停；主线程执行「提交后失效」；
        // 旧读恢复回填——版本已变，必须拒绝写入。
        CountDownLatch inLoader = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        Supplier<PostDetailContent> staleLoader = () -> {
            inLoader.countDown();
            try {
                if (!resume.await(5, TimeUnit.SECONDS)) {
                    Thread.currentThread().interrupt();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return old;
        };
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PostDetailContent> staleRead = pool.submit(
                    () -> cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, staleLoader));
            assertThat(inLoader.await(5, TimeUnit.SECONDS)).isTrue();

            // 提交后失效：版本前进（预热基线 1 次 + 本次 1 次 = 2）、内容键删除
            cache.evict(CacheNames.POST_DETAIL, key);
            assertThat(redisTemplate.opsForValue().get(versionKey(key))).isEqualTo("2");
            assertThat(redisTemplate.hasKey(l2Key(key))).isFalse();
            resume.countDown();

            PostDetailContent returned = staleRead.get(5, TimeUnit.SECONDS);
            assertThat(returned).as("DB 结果照常返回给调用方").isSameAs(old);
            assertThat(redisTemplate.opsForValue().get(l2Key(key)))
                    .as("旧内容未写回 L2").isNull();
            assertThat(l1Value(key)).as("旧内容未写回 L1").isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 提交后失效的旧空值哨兵回填被拒绝() throws Exception {
        String key = "post-fence-stale-sentinel";
        TwoLevelCache cache = cache();
        // 预热空值哨兵：先建立版本基线，查无结果 → L2 写入 __NULL__（版本匹配，正常回填）
        cache.evict(CacheNames.POST_DETAIL, key);
        assertThat(cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> null)).isNull();
        assertThat(redisTemplate.opsForValue().get(l2Key(key))).isEqualTo("__NULL__");
        // 清掉 L2 哨兵，让下面的旧读必须走 L1-miss → L2-miss → 重建路径，真正进入版本栅栏
        redisTemplate.delete(l2Key(key));

        CountDownLatch inLoader = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        Supplier<PostDetailContent> staleLoader = () -> {
            inLoader.countDown();
            try {
                if (!resume.await(5, TimeUnit.SECONDS)) {
                    Thread.currentThread().interrupt();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        };
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PostDetailContent> staleRead = pool.submit(
                    () -> cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, staleLoader));
            assertThat(inLoader.await(5, TimeUnit.SECONDS)).isTrue();

            cache.evict(CacheNames.POST_DETAIL, key);
            assertThat(redisTemplate.hasKey(l2Key(key))).isFalse();
            resume.countDown();

            PostDetailContent returned = staleRead.get(5, TimeUnit.SECONDS);
            assertThat(returned).as("哨兵语义：DB 查无结果照常返回 null").isNull();
            assertThat(redisTemplate.opsForValue().get(l2Key(key)))
                    .as("旧空值哨兵未写回 L2").isNull();
            assertThat(l1Value(key)).as("旧空值哨兵未写回 L1").isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 失效后新版本内容可正常回填并可命中() {
        String key = "post-fence-fresh";
        TwoLevelCache cache = cache();
        PostDetailContent old = content(key, "旧标题");
        cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> old);
        cache.evict(CacheNames.POST_DETAIL, key);

        PostDetailContent fresh = content(key, "新标题");
        PostDetailContent returned = cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> fresh);

        assertThat(returned).isSameAs(fresh);
        assertThat(redisTemplate.opsForValue().get(l2Key(key))).contains("新标题");
        assertThat(l1Value(key)).isSameAs(fresh);
    }

    @Test
    void 版本键缺失时降级查库且不回填() {
        String key = "post-fence-missing-version";
        TwoLevelCache cache = cache();
        PostDetailContent value = content(key, "无版本键内容");

        // 版本键从未创建（从未失效过）：视为异常，返回 DB 结果但不回填
        PostDetailContent returned = cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> value);

        assertThat(returned).isSameAs(value);
        assertThat(redisTemplate.opsForValue().get(l2Key(key)))
                .as("版本键缺失时内容键不得被回填（栅栏核心：不写 L2）").isNull();
        assertThat(l1Value(key)).as("降级窗口内将本次 DB 结果写回 L1 以限制回源频率（有界，短 TTL）")
                .isSameAs(value);
        assertThat(redisTemplate.hasKey(degradedKey(key))).as("异常期间写入有界降级标记").isTrue();
    }

    @Test
    void 版本键被删除后旧快照不被兜底接受() {
        String key = "post-fence-version-dropped";
        TwoLevelCache cache = cache();
        PostDetailContent old = content(key, "版本删除前内容");
        // 先建立版本基线并回填旧内容，再模拟版本键过期/被重置/丢失
        cache.evict(CacheNames.POST_DETAIL, key);
        cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> old);
        assertThat(redisTemplate.opsForValue().get(l2Key(key))).contains("版本删除前内容");
        cache.evict(CacheNames.POST_DETAIL, key);
        redisTemplate.delete(versionKey(key));

        PostDetailContent returned = cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class,
                () -> content(key, "回填快照"));

        assertThat(returned).as("DB 结果照常返回").isNotNull();
        assertThat(redisTemplate.opsForValue().get(l2Key(key)))
                .as("版本键缺失时不得以默认值兜底接受快照（栅栏核心：不写 L2）").isNull();
        assertThat(l1Value(key)).as("降级窗口内仅将本次 DB 结果写回 L1 限制回源频率，不写 L2 不引入 ABA")
                .isSameAs(returned);
    }

    @Test
    void 异常期间降级标记窗口内有界重试不重置() throws Exception {
        String key = "post-fence-degraded";
        TwoLevelCache cache = cache();
        PostDetailContent value = content(key, "降级期间内容");

        // 首次异常：写入降级标记（带 TTL）
        cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> value);
        long firstTtl = Objects.requireNonNull(redisTemplate.getExpire(degradedKey(key)));
        assertThat(firstTtl).isGreaterThan(0L).isLessThanOrEqualTo(DEGRADED_TTL_SECONDS);

        // 窗口内再次读：命中降级标记，直接降级查库，不再重复异常协调（TTL 不重置）。
        // 等待跨过一个完整秒，使 Redis 秒级粒度的 TTL 明确递减——证明标记未被重复刷新
        Thread.sleep(1200);
        cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> value);
        cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> value);
        long windowTtl = Objects.requireNonNull(redisTemplate.getExpire(degradedKey(key)));
        assertThat(windowTtl).as("窗口内降级标记不被重复刷新").isLessThan(firstTtl);
        assertThat(redisTemplate.opsForValue().get(l2Key(key)))
                .as("降级期间任何内容都不得写回内容键").isNull();

        // 窗口过后重新评估：手动失效重建版本键后，版本匹配可正常回填
        Thread.sleep(DEGRADED_TTL_SECONDS * 1000 + 200);
        cache.evict(CacheNames.POST_DETAIL, key);
        PostDetailContent fresh = content(key, "窗口恢复后内容");
        PostDetailContent returned = cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> fresh);
        assertThat(returned).isSameAs(fresh);
        assertThat(redisTemplate.opsForValue().get(l2Key(key))).contains("窗口恢复后内容");
    }

    @Test
    void 回填脚本失败时降级查库且不回填() {
        String key = "post-fence-script-failure";
        // 先建立版本基线（用真实 redis 失效一次），使读路径走到条件回填脚本而非降级分支
        TwoLevelCache baseline = cache();
        baseline.evict(CacheNames.POST_DETAIL, key);

        StringRedisTemplate spyRedis = spy(redisTemplate);
        // execute 的可变参数有 5 个（版本快照、内容、TTL、哨兵标记、哨兵字面量），
        // 末位单个 any() 只匹配一个元素会漏匹配；逐个 any() 才能命中这次回填脚本调用。
        doThrow(new RuntimeException("script boom"))
                .when(spyRedis).execute(any(RedisScript.class), anyList(),
                        any(), any(), any(), any(), any());
        TwoLevelCache cache = cacheWith(spyRedis);
        PostDetailContent value = content(key, "脚本故障内容");

        PostDetailContent returned = cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> value);

        assertThat(returned).as("脚本故障不得阻断读，DB 结果照常返回").isSameAs(value);
        assertThat(redisTemplate.opsForValue().get(l2Key(key)))
                .as("脚本故障时不得回填内容键").isNull();
        assertThat(l1Value(key)).as("脚本故障时不得回填 L1").isNull();
    }

    @Test
    void 非帖子详情缓存名不受版本栅栏影响() {
        String key = "user-1";
        TwoLevelCache cache = cache();
        PublicProfileResponse profile = new PublicProfileResponse(key, "昵称", "/a.png", "简介", 3, 5);
        assertThat(cache.get(CacheNames.PUBLIC_PROFILE, key, PublicProfileResponse.class, () -> profile))
                .isSameAs(profile);
        assertThat(redisTemplate.opsForValue().get("cache:publicProfile:" + key)).isNotNull();

        cache.evict(CacheNames.PUBLIC_PROFILE, key);

        // publicProfile 维持现有 evict 逻辑：内容键删除、不产生版本键与降级标记
        assertThat(redisTemplate.hasKey("cache:publicProfile:" + key)).isFalse();
        assertThat(redisTemplate.hasKey("cache:publicProfile:" + key + ":version")).isFalse();
        assertThat(redisTemplate.hasKey("cache:publicProfile:" + key + ":degraded")).isFalse();

        // 无版本栅栏：再次读可正常重建
        PublicProfileResponse rebuilt = cache.get(CacheNames.PUBLIC_PROFILE, key, PublicProfileResponse.class,
                () -> profile);
        assertThat(rebuilt).isSameAs(profile);
    }

    @Test
    void 版本栅栏下并发重建仍只查库一次() throws Exception {
        String key = "post-fence-breakdown";
        TwoLevelCache cache = cache();
        PostDetailContent old = content(key, "预热内容");
        cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> old);
        cache.evict(CacheNames.POST_DETAIL, key);

        AtomicInteger rebuilds = new AtomicInteger();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGun = new CountDownLatch(1);
        List<Future<PostDetailContent>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startGun.await();
                    return cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> {
                        rebuilds.incrementAndGet();
                        sleep(50);
                        return content(key, "并发重建内容");
                    });
                }));
            }
            startGun.countDown();
            Set<String> titles = new HashSet<>();
            for (Future<PostDetailContent> f : futures) {
                titles.add(f.get(5, TimeUnit.SECONDS).title());
            }
            assertThat(rebuilds.get()).as("版本栅栏不得破坏防击穿：DB 只重建一次").isEqualTo(1);
            assertThat(titles).containsExactly("并发重建内容");
        } finally {
            pool.shutdownNow();
        }
    }

    private String l2Key(String key) {
        return "cache:postDetail:" + key;
    }

    private String versionKey(String key) {
        return l2Key(key) + ":version";
    }

    private String degradedKey(String key) {
        return l2Key(key) + ":degraded";
    }

    private Object l1Value(String key) {
        Cache.ValueWrapper wrapper = Objects.requireNonNull(l1.getCache(CacheNames.POST_DETAIL)).get(key);
        return wrapper == null ? null : wrapper.get();
    }

    private static PostDetailContent content(String id, String title) {
        return new PostDetailContent(id, PostType.GENERAL, "攻略", title, "摘要-" + title,
                "正文-" + title, null, LocalDateTime.now(), 0, 0, List.of(), null, List.of());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
