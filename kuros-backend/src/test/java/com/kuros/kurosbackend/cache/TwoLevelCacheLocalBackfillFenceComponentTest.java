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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * 本地缓存（L1）回填与失效交错的组件级回归测试（Issue #206 / #202 规格）。
 *
 * 复现的缺陷：读请求在「读出 L2 旧值 / 加锁重查旧值 / 查库拿到旧值」之后、回填 L1 之前，
 * 本节点发生了一次本地失效（写路径 evict 或 pub/sub 监听清 L1）。若无本地代数协调，
 * 旧值随后被装回 L1，本节点在 L1 TTL（10s）内长期读到旧值——#205 的版本栅栏只保护 L2
 * 回填，覆盖不到这个「L2/DB 已读出旧值 → 本节点失效 → 恢复回填」的本地交错。
 *
 * 这里直接测 {@link TwoLevelCache} 公共接口（get / evict / evictLocalL1），用真实 Redis
 * （Testcontainers）与可控 loader 制造确定性交错，断言外部可见行为：返回值照常，但旧内容
 * 绝不进入本节点 L1；失效完成后的正常重建仍可正常回填 L1。
 *
 * 交错的确定性通过公开接缝实现，不绑定内部实现：
 * - L2 命中分支：用 Cache spy 在 L1 miss 的 get 上挂起，失效发生在读 L2 之前、回填之前；
 * - 加锁重查分支：用 DistributedLock spy 在 tryLock 上挂起，失效发生在抢锁后重查 L2 之前；
 * - 数据库回源分支：用可控 loader 在查库上挂起，失效发生在查库之后、回填之前。
 * 这些挂起点都在「本地代数快照之后、L1 写入之前」，正是本地回填保护要覆盖的窗口。
 */
@Tag("integration")
@Testcontainers
class TwoLevelCacheLocalBackfillFenceComponentTest {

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

    private TwoLevelCache cache() {
        return cacheWith(l1, new DistributedLock(redisTemplate));
    }

    private TwoLevelCache cacheWith(CacheManager manager, DistributedLock lock) {
        @SuppressWarnings("unchecked")
        ObjectProvider<CacheManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(manager);
        return new TwoLevelCache(provider, redisTemplate, lock,
                "caffeine", 60, 30, 3, 3, 50, VERSION_TTL_SECONDS, DEGRADED_TTL_SECONDS);
    }

    /**
     * L2 命中回填 L1：读请求已从 L2 读出旧值，恢复回填前本节点失效，旧值不得写回 L1。
     * 覆盖 get() 中 l2.state()==HIT 分支的 l1.put。
     */
    @Test
    void L2命中后本节点失效则旧值不回填L1() throws Exception {
        String key = "post-local-l2-hit";
        PostDetailContent old = content(key, "L2旧标题");
        // 预热：建立版本基线 + 回填 L1/L2
        TwoLevelCache warm = cache();
        warm.evict(CacheNames.POST_DETAIL, key);
        assertThat(warm.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> old)).isSameAs(old);
        assertThat(l1Value(key)).isSameAs(old);

        // 只清 L1，保留 L2 与版本基线：下面的读必须走 L1-miss → L2-hit → 回填 L1
        l1.getCache(CacheNames.POST_DETAIL).evict(key);
        assertThat(l1Value(key)).isNull();

        // 在 L1 miss 的 get 上挂起读请求：此刻它即将读 L2 旧值，尚未回填 L1
        CountDownLatch inRead = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        Cache spyCache = spyCacheBlockingGet(key, inRead, resume);
        TwoLevelCache cache = cacheWith(managerWith(spyCache), new DistributedLock(redisTemplate));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PostDetailContent> read = pool.submit(
                    () -> cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class,
                            () -> content(key, "不应被调用的DB值")));
            assertThat(inRead.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(l1Value(key)).as("读请求尚未回填 L1").isNull();

            // 本节点失效：清 L1 并推进本地代数
            cache.evictLocalL1(CacheNames.POST_DETAIL, key);
            resume.countDown();

            PostDetailContent returned = read.get(5, TimeUnit.SECONDS);
            assertThat(returned).as("L2 旧值照常返回给调用方").isNotNull();
            assertThat(l1Value(key)).as("失效后旧 L2 值不得回填 L1").isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 加锁后重查 L2 命中回填 L1：读请求抢到重建锁、重查 L2 读到旧值，回填前本节点失效，
     * 旧值不得写回 L1。覆盖 rebuild 中双重检查 recheck.state()==HIT 分支的 l1.put。
     */
    @Test
    void 加锁重查命中后本节点失效则旧值不回填L1() throws Exception {
        String key = "post-local-recheck";
        PostDetailContent old = content(key, "重查旧标题");
        // 预热：建立版本基线 + 回填 L1/L2
        TwoLevelCache warm = cache();
        warm.evict(CacheNames.POST_DETAIL, key);
        warm.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> old);
        // 清 L1 + L2，保留版本基线：读路径走 rebuild，抢锁后重查 L2
        l1.getCache(CacheNames.POST_DETAIL).evict(key);
        redisTemplate.delete(l2Key(key));
        assertThat(l1Value(key)).isNull();

        // 在 tryLock 上挂起读请求：此刻它已走到抢锁，即将重查 L2
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        DistributedLock spyLock = spyLockBlockingTryLock(locked, resume);
        TwoLevelCache cache = cacheWith(l1, spyLock);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PostDetailContent> read = pool.submit(
                    () -> cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class,
                            () -> content(key, "不应被调用的DB值")));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

            // 模拟持锁者（另一线程/节点）已重建 L2 为旧值；同时本节点失效
            redisTemplate.opsForValue().set(l2Key(key), toJson(old), java.time.Duration.ofSeconds(60));
            cache.evictLocalL1(CacheNames.POST_DETAIL, key);
            resume.countDown();

            PostDetailContent returned = read.get(5, TimeUnit.SECONDS);
            assertThat(returned).as("重查命中的 L2 值照常返回给调用方").isNotNull();
            assertThat(l1Value(key)).as("失效后旧值不得回填 L1").isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 数据库回源回填 L1：读请求已从 DB 读到旧值，恢复回填前本节点失效，旧值不得写回 L1。
     * 覆盖 rebuild 中 loaded != null 分支（版本栅栏下为 APPLIED 之后的 l1.put）。
     */
    @Test
    void 数据库回源后本节点失效则旧值不回填L1() throws Exception {
        String key = "post-local-db";
        PostDetailContent old = content(key, "DB旧标题");
        TwoLevelCache cache = cache();
        cache.evict(CacheNames.POST_DETAIL, key);
        cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> old);
        // 清干净两层，只留版本基线：读路径必须走 L2-miss → 查库重建 → 回填
        l1.getCache(CacheNames.POST_DETAIL).evict(key);
        redisTemplate.delete(l2Key(key));
        assertThat(l1Value(key)).isNull();

        CountDownLatch inLoader = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        Supplier<PostDetailContent> staleLoader = () -> {
            inLoader.countDown();
            awaitQuietly(resume);
            return content(key, "回填前读到的旧值");
        };
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PostDetailContent> read = pool.submit(
                    () -> cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, staleLoader));
            assertThat(inLoader.await(5, TimeUnit.SECONDS)).isTrue();

            // 查库拿到旧值后、回填 L1 前，本节点失效（仅清本地 L1，版本代数不变——
            // 这正是 #205 版本栅栏覆盖不到、需本地代数单独保护的本地交错）
            cache.evictLocalL1(CacheNames.POST_DETAIL, key);
            resume.countDown();

            PostDetailContent returned = read.get(5, TimeUnit.SECONDS);
            assertThat(returned).as("DB 结果照常返回给调用方").isNotNull();
            assertThat(l1Value(key)).as("失效后旧值不得回填 L1").isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 本地失效（pub/sub 监听清 L1）与并发回填交错：同一分段的失效在回填写入 L1 之前推进代数，
     * 回填不得写入旧值；失效之后的正常重建仍可正常回填 L1（保护不破坏功能）。
     */
    @Test
    void 本地失效与并发回填交错时不写入旧值且正常重建可回填() throws Exception {
        String key = "post-local-interleave";
        PostDetailContent old = content(key, "交错前标题");
        TwoLevelCache cache = cache();
        cache.evict(CacheNames.POST_DETAIL, key);
        cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> old);
        // 清 L1 + L2，保留版本基线，让读路径走重建分支
        l1.getCache(CacheNames.POST_DETAIL).evict(key);
        redisTemplate.delete(l2Key(key));

        CountDownLatch inLoader = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        Supplier<PostDetailContent> staleLoader = () -> {
            inLoader.countDown();
            awaitQuietly(resume);
            return content(key, "交错旧值");
        };
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PostDetailContent> read = pool.submit(
                    () -> cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, staleLoader));
            assertThat(inLoader.await(5, TimeUnit.SECONDS)).isTrue();

            // 模拟 pub/sub 监听收到失效广播后清本节点 L1（与回填同分段交错）
            cache.evictLocalL1(CacheNames.POST_DETAIL, key);
            resume.countDown();

            PostDetailContent returned = read.get(5, TimeUnit.SECONDS);
            assertThat(returned).as("DB 结果照常返回").isNotNull();
            assertThat(l1Value(key)).as("失效后旧值不得回填 L1").isNull();

            // 保护不得破坏正常功能：清掉陈旧回填的 L2 后，失效之后的版本匹配读仍可回填 L1
            redisTemplate.delete(l2Key(key));
            PostDetailContent fresh = content(key, "失效后新值");
            PostDetailContent rebuilt = cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> fresh);
            assertThat(rebuilt).isSameAs(fresh);
            assertThat(l1Value(key)).as("正常重建仍可回填 L1").isSameAs(fresh);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 空值语义不受本地回填保护影响：命中空值哨兵直接返回 null、不回填，保持 #205 与既有防穿透契约。
     */
    @Test
    void 空值语义不受本地回填保护影响() {
        String key = "post-local-sentinel";
        TwoLevelCache cache = cache();
        cache.evict(CacheNames.POST_DETAIL, key);

        assertThat(cache.get(CacheNames.POST_DETAIL, key, PostDetailContent.class, () -> null)).isNull();
        // 空值不回填 L1（哨兵只存 L2），与 #205 及既有行为一致
        assertThat(l1Value(key)).isNull();
    }

    /**
     * 非帖子详情缓存名（publicProfile）：本地回填保护不得改变其失效与重建行为，
     * 仍可正常回填，且 evict 不产生版本键/降级标记。
     */
    @Test
    void 非帖子详情缓存的本地回填行为不受影响() {
        String key = "user-local-1";
        TwoLevelCache cache = cache();
        PublicProfileResponse profile = new PublicProfileResponse(key, "昵称", "/a.png", "简介", 3, 5);
        assertThat(cache.get(CacheNames.PUBLIC_PROFILE, key, PublicProfileResponse.class, () -> profile))
                .isSameAs(profile);
        assertThat(l1Profile(key)).isSameAs(profile);

        cache.evict(CacheNames.PUBLIC_PROFILE, key);
        assertThat(l1Profile(key)).isNull();
        assertThat(redisTemplate.hasKey("cache:publicProfile:" + key + ":version")).isFalse();

        // 失效后重建仍可回填
        assertThat(cache.get(CacheNames.PUBLIC_PROFILE, key, PublicProfileResponse.class, () -> profile))
                .isSameAs(profile);
        assertThat(l1Profile(key)).isSameAs(profile);
    }

    /** 缓存关闭模式（spring.cache.type=none）：get 直传 loader、evict 直接返回，不触碰任何缓存层。 */
    @Test
    void 缓存关闭模式行为不变() {
        @SuppressWarnings("unchecked")
        ObjectProvider<CacheManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        TwoLevelCache cache = new TwoLevelCache(provider, redisTemplate, new DistributedLock(redisTemplate),
                "none", 60, 30, 3, 3, 50, VERSION_TTL_SECONDS, DEGRADED_TTL_SECONDS);

        PostDetailContent value = content("off", "关闭模式标题");
        assertThat(cache.get(CacheNames.POST_DETAIL, "off-key", PostDetailContent.class, () -> value))
                .isSameAs(value);
        // 关闭模式不触碰 L2（无版本键、无内容键、无降级标记）
        assertThat(redisTemplate.hasKey(l2Key("off-key"))).isFalse();
        cache.evict(CacheNames.POST_DETAIL, "off-key");
        cache.evictLocalL1(CacheNames.POST_DETAIL, "off-key");
    }

    // ---- 交错接缝：通过 spy 在公开行为点挂起读请求 ----

    /** 包装 postDetail 缓存，在指定键的 get 上挂起首次调用（读请求即将读 L2、尚未回填 L1 的时点）。 */
    private Cache spyCacheBlockingGet(String key, CountDownLatch inRead, CountDownLatch resume) {
        Cache real = Objects.requireNonNull(l1.getCache(CacheNames.POST_DETAIL));
        Cache spyCache = spy(real);
        doAnswer(invocation -> {
            inRead.countDown();
            awaitQuietly(resume);
            return invocation.callRealMethod();
        }).when(spyCache).get(key);
        return spyCache;
    }

    /** 包装 DistributedLock，在 tryLock 上挂起首次调用（读请求已走到抢锁、即将重查 L2 的时点）。 */
    private DistributedLock spyLockBlockingTryLock(CountDownLatch locked, CountDownLatch resume) {
        DistributedLock spyLock = spy(new DistributedLock(redisTemplate));
        doAnswer(invocation -> {
            locked.countDown();
            awaitQuietly(resume);
            return invocation.callRealMethod();
        }).when(spyLock).tryLock(anyString(), anyInt());
        return spyLock;
    }

    /** 让 postDetail 走 spyCache、其余缓存名走原管理器。 */
    private CacheManager managerWith(Cache spyCache) {
        return new CacheManager() {
            @Override
            public Cache getCache(String name) {
                return CacheNames.POST_DETAIL.equals(name) ? spyCache : l1.getCache(name);
            }

            @Override
            public Collection<String> getCacheNames() {
                return l1.getCacheNames();
            }
        };
    }

    private String l2Key(String key) {
        return "cache:postDetail:" + key;
    }

    private Object l1Value(String key) {
        Cache.ValueWrapper wrapper = Objects.requireNonNull(l1.getCache(CacheNames.POST_DETAIL)).get(key);
        return wrapper == null ? null : wrapper.get();
    }

    private Object l1Profile(String key) {
        Cache.ValueWrapper wrapper = Objects.requireNonNull(l1.getCache(CacheNames.PUBLIC_PROFILE)).get(key);
        return wrapper == null ? null : wrapper.get();
    }

    private static PostDetailContent content(String id, String title) {
        return new PostDetailContent(id, PostType.GENERAL, "攻略", title, "摘要-" + title,
                "正文-" + title, null, LocalDateTime.now(), 0, 0, List.of(), null, List.of());
    }

    private static String toJson(PostDetailContent content) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .writeValueAsString(content);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                Thread.currentThread().interrupt();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
