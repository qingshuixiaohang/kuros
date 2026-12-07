package com.kuros.kurosbackend.shared.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 两级缓存读组件（切片 #13 / ADR 0006 D1）：L1 Caffeine（进程内、纳秒、短 TTL）→
 * L2 Redis（跨节点共享、毫秒、长 TTL、JSON 字符串）→ DB（loader 重建），命中即返回并逐层回填。
 *
 * 为什么不用 Spring 的 @Cacheable 注解？
 * 注解式缓存只能表达「单层、命中即返回」，无法表达本组件的复合读流：
 * L1→L2→DB 三级穿透、L2 命中后回填 L1、L2-miss 时的互斥锁重建（rp-02）、空值哨兵防穿透（rp-02）。
 * 这些逻辑必须显式编排，故把缓存从「注解切面」下沉为「可组合的读组件」。
 *
 * 层级职责与 TTL 的取舍：
 * - L1 复用 {@link CacheManager}（CaffeineCacheManager）托管的缓存，TTL 在 CacheConfig 配（10s）。
 *   短 TTL 是「跨节点不一致窗口」的上界——即便 pub/sub 失效消息丢失（rp-03），最长 10s 自然收敛。
 * - L2 用 String 结构存 JSON（而非 JDK 序列化）：可读、跨语言、跨重启共享，且 value 结构演进时
 *   旧条目反序列化失败会被降级为 miss（见 readL2 的容错），不会污染读路径。
 *
 * 两条防高并发的纪律（rp-02）：
 * - 防击穿（breakdown）：热帖 L2 过期瞬间，成百上千并发同时 miss，若都穿透 DB 会瞬间打垮库。
 *   用 {@link DistributedLock} 抢一把「重建锁」，只放一个请求去 DB 重建，其余短暂自旋等它回填 L2。
 * - 防穿透（penetration）：查询根本不存在的 id（如爬虫/攻击）每次都 miss、每次都打 DB。
 *   DB 查无结果时往 L2 写一个短 TTL 的 {@code __NULL__} 空值哨兵，后续命中哨兵直接返回 null、不打 DB。
 *
 * 容错纪律：Redis/锁/序列化故障绝不阻断读——L2 读写、加锁解锁异常一律降级（miss / 直查 DB / 不回填）。
 * 「缓存与锁是加速器与协调器，不是数据源」，任何一环故障都不能让请求失败，最多退回直查 DB。
 *
 * 测试开关：{@code spring.cache.type=none} 时 enabled=false，get 直接透传 loader、evict 直接返回，
 * L1/L2/锁全程不触碰——保护主测试套件「每用例直查 DB、行为可预测」的既有约定。
 */
@Component
public class TwoLevelCache {

    private static final Logger log = LoggerFactory.getLogger(TwoLevelCache.class);

    /** L2 key 前缀：cache:{cacheName}:{key}，与业务 key（如 interaction:*、feed:*）命名空间隔离。 */
    private static final String L2_KEY_PREFIX = "cache:";

    /**
     * 跨节点失效广播频道前缀：cache:evict:{cacheName}（rp-03）。
     * 订阅方按模式 cache:evict:* 监听（见 CachePubSubConfig），收到消息只清「本节点」的 L1。
     * public 供发布方（本类 evict）与订阅方（CacheEvictionListener / 配置）共用同一命名契约。
     */
    public static final String EVICT_CHANNEL_PREFIX = "cache:evict:";

    /** 重建锁 key 前缀：lock:{cacheName}:{key}，复用 #5 DistributedLock 的命名习惯。 */
    private static final String LOCK_PREFIX = "lock:";

    /**
     * 空值哨兵：DB 查无结果时写入 L2 的占位串。
     * 为什么用一个不可能与真实 JSON 相等的字面量？真实内容序列化后一定是以 '{' 开头的 JSON 对象，
     * 而 "__NULL__" 永远不可能反序列化成目标类型，故能安全区分「缓存了一个空结果」与「缓存了真实内容」。
     */
    private static final String NULL_SENTINEL = "__NULL__";

    /**
     * 版本键后缀：内容键 {@code cache:postDetail:{id}} 的版本键为
     * {@code cache:postDetail:{id}:version}，整数字符串（INCR 产生）。
     * 与内容键同前缀相邻，失效/回填脚本一次访问两个键。仅对 {@link CacheNames#POST_DETAIL} 生效。
     */
    static final String VERSION_SUFFIX = ":version";

    /**
     * 降级标记后缀：版本键异常（缺失/过期/重置/不匹配）期间的短 TTL 标记
     * {@code cache:postDetail:{id}:degraded}，用于限制异常期间的回源/重建尝试频率，
     * 而非用旧值放行。仅对 {@link CacheNames#POST_DETAIL} 生效。
     */
    static final String DEGRADED_SUFFIX = ":degraded";

    /**
     * 失效（写侧）Lua 原子脚本，仅用于版本化缓存名（{@link CacheNames#POST_DETAIL}）：
     * KEYS[1]=版本键，KEYS[2]=内容键（含空值哨兵），KEYS[3]=降级标记键。
     * 原子完成「版本代数前进 INCR → 版本键刷新 TTL EXPIRE → 删除内容键 DEL → 清除降级标记 DEL」。
     * 三步（含清标记）用 Lua 保证原子，避免「INCR 后、DEL 前」的窗口内回填脚本读到旧代数而把旧内容写回。
     * 内容键若为 {@code __NULL__} 哨兵同样被 DEL，无需单独处理。清除降级标记：失效已重建出健康的
     * 版本状态，异常状态随之解除，故撤销降级窗口，让后续读立即回到版本栅栏的正常路径。
     * @return 版本键的新代数（Long）
     */
    private static final RedisScript<Long> INVALIDATE_VERSIONED = new DefaultRedisScript<>(
            "redis.call('incr', KEYS[1]); "
                    + "redis.call('expire', KEYS[1], ARGV[1]); "
                    + "redis.call('del', KEYS[2], KEYS[3]); return tonumber(redis.call('get', KEYS[1]))",
            Long.class);

    /**
     * 条件回填（读侧）Lua 脚本，仅用于版本化缓存名，在 L2 miss 且需查库重建时执行。
     * KEYS[1]=版本键，KEYS[2]=内容键。ARGV[1]=读取时记录的代数，ARGV[2]=待写入内容，
     * ARGV[3]=内容 TTL，ARGV[4]=是否空值哨兵（"1" 写哨兵，"0" 写内容），ARGV[5]=空值哨兵字面量。
     *
     * 返回值语义（区分三种结果，供调用方决定是否回填）：
     * - "APPLIED"：代数未变且内容键不存在，已写入（内容或哨兵），调用方应回填 L1 并返回；
     * - "VERSION_CHANGED"：代数已变（期间发生过提交失效），拒绝写入，调用方返回 DB 结果但不回填；
     * - "VERSION_MISSING"：版本键缺失/过期/被重置，视为异常，拒绝写入，调用方降级查库但不回填。
     *
     * 任何情况下都不会把未校验的内容写回内容键，故不引入 ABA。脚本失败由调用方 catch 后降级不回填。
     */
    private static final RedisScript<String> BACKFILL_VERSIONED = new DefaultRedisScript<>(
            "local v = redis.call('get', KEYS[1]); "
                    + "if v == false then return 'VERSION_MISSING' end; "
                    + "if v ~= ARGV[1] then return 'VERSION_CHANGED' end; "
                    + "if redis.call('exists', KEYS[2]) == 1 then return 'VERSION_CHANGED' end; "
                    + "if ARGV[4] == '1' then redis.call('set', KEYS[2], ARGV[5], 'EX', ARGV[3]) "
                    + "else redis.call('set', KEYS[2], ARGV[2], 'EX', ARGV[3]) end; "
                    + "return 'APPLIED'",
            String.class);

    /**
     * L2 序列化专用 ObjectMapper（Jackson 2）。
     *
     * 为什么自建而不注入 Spring 的 ObjectMapper bean？
     * Spring Boot 4 默认改用 Jackson 3（包名 tools.jackson.*）做 web 序列化，容器里根本没有
     * com.fasterxml.jackson.databind.ObjectMapper 这个 bean（注入会直接启动失败）。本项目的 Jackson 2
     * 是为 sa-token-redis-jackson 显式引入的（它用 Jackson 2 序列化会话到 Redis）。这里同样用 Jackson 2
     * 自建一个 mapper：① 与现有 Redis 序列化技术栈一致；② 自包含、不依赖 web 层的 Jackson 3 配置；
     * ③ 缓存的类型（PostDetailContent / PublicProfileResponse）由本组件全权掌控，无需复用 web mapper 的定制。
     * 注册 JavaTimeModule 支持 LocalDateTime；关闭 WRITE_DATES_AS_TIMESTAMPS 让日期序列化为 ISO-8601 字符串（可读、跨版本稳定）。
     */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final CacheManager l1CacheManager;
    private final StringRedisTemplate redis;
    private final DistributedLock distributedLock;
    private final boolean enabled;
    private final Duration l2Ttl;
    private final Duration sentinelTtl;
    private final Duration versionTtl;
    private final Duration degradedTtl;
    private final int lockTtlSeconds;
    private final int spinRetries;
    private final long spinMillis;
    private final HotKeyDetector hotKeyDetector;
    private final boolean l1AdmissionEnabled;
    private final boolean softEvictEnabled;
    private final long softEvictTtlMs;
    private final MeterRegistry meterRegistry;
    private final com.github.benmanes.caffeine.cache.Cache<String, Object> hotSoftCache;

    /**
     * 本地缓存（L1）回填保护（Issue #206）：固定分段锁 + 每段单调递增的本地代数。
     * 读路径在读 L2/查库前记录代数快照，回填 L1 前在同一分段锁下复核；本节点失效
     * （{@link #evict} / {@link #evictLocalL1}）在同一分段锁下推进代数并清 L1。
     * 这样「读出旧值 → 本节点失效 → 恢复回填」的本地交错会被代数变化检出并跳过旧值写入。
     * 详见 {@link LocalBackfillGuard}。
     */
    private final LocalBackfillGuard localGuard = new LocalBackfillGuard();

    /**
     * @param cacheManagerProvider L1 缓存管理器的「可选」提供者。
     *   为什么用 ObjectProvider 而不是直接注入 CacheManager？
     *   本项目 {@code @EnableCaching} 只挂在 CacheConfig 上，而 CacheConfig 是 {@code @ConditionalOnExpression(type != none)}。
     *   当 {@code spring.cache.type=none}（主测试套件）时 CacheConfig 不加载 → 无 {@code @EnableCaching} →
     *   Spring Boot 的 CacheAutoConfiguration（{@code @ConditionalOnBean(CacheAspectSupport)}）也不激活 →
     *   容器里根本没有 CacheManager bean。直接注入会启动失败；用 ObjectProvider.getIfAvailable() 允许其为 null。
     *   而 type=none 时 enabled=false，get/evict 都会提前旁路、从不触碰 L1，故 l1CacheManager 为 null 完全安全。
     * @param lockTtlSeconds   重建锁 TTL（秒）：持锁者若崩溃，锁最多这么久自动释放，不会永久死锁。
     * @param spinRetries      未抢到锁时的自旋次数。
     * @param spinMillis       每次自旋的等待毫秒；总等待窗口 = spinRetries × spinMillis，超过则降级直查 DB。
     * @param versionTtlSeconds   版本键 TTL（秒）：版本是协调代数而非数据源，TTL 显著长于内容键 TTL（见 redis-version-lifecycle.md），
     *                            保证在任意内容键存活期内版本键稳定。版本键缺失/过期一律按异常降级，不依赖其跨重启存活。
     * @param degradedTtlSeconds  版本异常期间降级标记 TTL（秒）：短 TTL 限制异常期间的回源/重建尝试频率，
     *                            而非用旧值放行——任何情况下都不把未校验内容写回内容键，故不引入 ABA。
     */
    public TwoLevelCache(ObjectProvider<CacheManager> cacheManagerProvider,
                         StringRedisTemplate redis, DistributedLock distributedLock, String cacheType,
                         long l2TtlSeconds, long sentinelTtlSeconds, int lockTtlSeconds, int spinRetries,
                         long spinMillis, long versionTtlSeconds, long degradedTtlSeconds) {
        this(cacheManagerProvider, redis, distributedLock, cacheType, l2TtlSeconds, sentinelTtlSeconds,
                lockTtlSeconds, spinRetries, spinMillis, versionTtlSeconds, degradedTtlSeconds,
                null, null, false, false, 1500);
    }

    @Autowired
    public TwoLevelCache(ObjectProvider<CacheManager> cacheManagerProvider, StringRedisTemplate redis,
                         DistributedLock distributedLock,
                         @Value("${spring.cache.type:caffeine}") String cacheType,
                         @Value("${app.cache.l2.ttl-seconds:60}") long l2TtlSeconds,
                         @Value("${app.cache.sentinel-ttl-seconds:30}") long sentinelTtlSeconds,
                         @Value("${app.cache.lock-ttl-seconds:3}") int lockTtlSeconds,
                         @Value("${app.cache.spin-retries:3}") int spinRetries,
                         @Value("${app.cache.spin-millis:50}") long spinMillis,
                         @Value("${app.cache.version-ttl-seconds:604800}") long versionTtlSeconds,
                         @Value("${app.cache.version-degraded-ttl-seconds:20}") long degradedTtlSeconds,
                         ObjectProvider<HotKeyDetector> hotKeyDetectorProvider,
                         ObjectProvider<MeterRegistry> meterRegistryProvider,
                         @Value("${app.cache.hotspot.l1-admission-enabled:false}") boolean l1AdmissionEnabled,
                         @Value("${app.cache.hotspot.soft-evict-enabled:false}") boolean softEvictEnabled,
                         @Value("${app.cache.hotspot.soft-evict-ttl-ms:1500}") long softEvictTtlMs) {
        this.l1CacheManager = cacheManagerProvider.getIfAvailable();
        this.redis = redis;
        this.distributedLock = distributedLock;
        this.enabled = !"none".equalsIgnoreCase(cacheType);
        this.l2Ttl = Duration.ofSeconds(l2TtlSeconds);
        this.sentinelTtl = Duration.ofSeconds(sentinelTtlSeconds);
        this.lockTtlSeconds = lockTtlSeconds;
        this.spinRetries = spinRetries;
        this.spinMillis = spinMillis;
        this.versionTtl = Duration.ofSeconds(versionTtlSeconds);
        this.degradedTtl = Duration.ofSeconds(degradedTtlSeconds);
        this.hotKeyDetector = hotKeyDetectorProvider == null ? null : hotKeyDetectorProvider.getIfAvailable();
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        this.l1AdmissionEnabled = l1AdmissionEnabled;
        this.softEvictEnabled = softEvictEnabled;
        this.softEvictTtlMs = softEvictTtlMs;
        this.hotSoftCache = softEvictEnabled && softEvictTtlMs > 0
                ? Caffeine.newBuilder().expireAfterWrite(softEvictTtlMs, TimeUnit.MILLISECONDS).maximumSize(256).build()
                : null;
    }

    /**
     * 三级读流：L1 hit → 返回；L1 miss → L2 hit → 回填 L1 → 返回；L2 命中空值哨兵 → 返回 null（不打 DB）；
     * L2 miss → 互斥重建（见 {@link #rebuild}）→ 回填 L2 + L1 → 返回。
     *
     * 返回 null 的两种语义（调用方按「资源不存在」处理，如抛 ResourceNotFoundException）：
     * ① loader 真的查无结果（本次写入了哨兵）；② 命中了此前写入的哨兵（本次未查 DB）。
     *
     * @param cacheName 缓存名（同时决定 L1 的 Caffeine 缓存与 L2 的 key 命名空间）
     * @param key       业务键（如 postId / userId）
     * @param type      L2 反序列化目标类型
     * @param loader    L2 也 miss 时的 DB 重建逻辑；返回 null 表示「查无此资源」
     */
    public <T> T get(String cacheName, String key, Class<T> type, Supplier<T> loader) {
        if (!enabled) {
            return loader.get();
        }
        Cache l1 = l1CacheManager != null ? l1CacheManager.getCache(cacheName) : null;
        String hotspotKey = hotkey(cacheName, key);
        if (hotKeyDetector != null) hotKeyDetector.observe(hotspotKey);

        // 本地代数快照：在读 L1/L2/DB 之前记录，回填 L1 前复核。快照早于整个读路径，
        // 因此「读出旧值 → 本节点失效 → 恢复回填」窗口内的任何本地失效都会在复核时被检出并跳过旧值写入。
        // 快照是无锁的 AtomicLong 读，不阻塞读路径。
        long localEpoch = localGuard.beginBackfill(cacheName, key);

        // L1：进程内命中，纳秒级返回
        if (l1 != null) {
            Cache.ValueWrapper wrapper = l1.get(key);
            if (wrapper != null) {
                T hit = type.cast(wrapper.get());
                if (hit != null) {
                    return hit;
                }
            }
        }

        if (hotSoftCache != null) {
            Object softHit = hotSoftCache.getIfPresent(hotspotKey);
            if (softHit != null) {
                recordMetric("cache.hotspot.local.hit", "postDetailSoft");
                return type.cast(softHit);
            }
        }

        // L2：跨节点共享。三态——命中真实值 / 命中空值哨兵 / 未命中
        String l2Key = l2Key(cacheName, key);
        L2Result<T> l2 = readL2(l2Key, type);
        if (l2.state() == L2State.HIT) {
            backfillL1(cacheName, key, localEpoch, l1, l2.value());
            return l2.value();
        }
        if (l2.state() == L2State.NULL_SENTINEL) {
            // 命中空值哨兵：DB 里就是没有，直接返回 null（不打 DB）——防穿透
            return null;
        }

        // L2 MISS：互斥重建，防击穿
        return rebuild(cacheName, key, l2Key, type, loader, l1, localEpoch);
    }

    /**
     * 失效一个键（写路径内容变更时调用）：清本节点 L1 + 删共享 L2（含可能存在的空值哨兵）+ 广播通知其他节点清各自 L1（rp-03）。
     *
     * 三步的顺序与理由：
     * 1. 先清本节点 L1（同步、不依赖 pub/sub 往返）——写节点自身第一时间不会读到旧值；
     * 2. 删 L2（跨节点共享层）——其他节点 L1 miss 后回源会看到「已失效」；
     * 3. 广播失效消息——让「其他节点」准实时清掉各自仍持有的 L1（否则要等 L1 短 TTL 到期）。
     * pub/sub 可能丢消息（Redis 瞬断），此时 L1 短 TTL（10s，见 CacheConfig）作为兜底上界自然收敛。
     *
     * 对版本化缓存名（{@link CacheNames#POST_DETAIL}），第 2 步替换为 Lua 原子「版本代数前进 INCR +
     * 版本键刷新 TTL + 删除内容键」，保证「代数前进」与「内容键删除」不可分割——否则在两者之间，
     * 一个已在记录旧代数、尚未回填的读请求会因代数未变而把旧快照写回（ABA 回填污染）。版本栅栏
     * 只保护帖子详情，其他缓存名维持原「仅删内容键」逻辑。
     */
    /**
     * 本类的 catch 块统一把异常对象作为日志的最后一个参数传入，而不是
     * {@code e.getMessage()}。SLF4J 见到末尾是 Throwable 会自动附上完整
     * 栈——缓存故障排查时能看到的只有这些 warn 行，丢栈就等于丢掉异常
     * 类型和调用路径，只剩一句不知道从哪来的 message。
     *
     * 注意因此不要在消息末尾再放 {@code ": {}"} 占位符：那会打印异常的
     * toString（{@code java.lang.RuntimeException: xxx}），和 SLF4J 追加
     * 的栈重复。
     */
    public void evict(String cacheName, String key) {
        if (!enabled) {
            return;
        }
        evictLocalL1(cacheName, key);
        String l2Key = l2Key(cacheName, key);
        if (isVersioned(cacheName)) {
            invalidateVersioned(cacheName, key, l2Key);
        } else {
            try {
                redis.delete(l2Key);
            } catch (RuntimeException e) {
                log.warn("L2 缓存删除失败 cacheName={} key={}", cacheName, key, e);
            }
        }
        publishEviction(cacheName, key);
    }

    /**
     * 版本化失效：Lua 原子 INCR 版本键 + EXPIRE(版本 TTL) + DEL 内容键。
     * 失败（Redis 故障）不阻断写——L1 已清、内容键可能残留，但版本代数未前进，
     * 后续读路径的回填会因代数不匹配或版本键存在而被拒，不会用旧值放行。
     */
    private void invalidateVersioned(String cacheName, String key, String l2Key) {
        try {
            redis.execute(INVALIDATE_VERSIONED,
                    List.of(versionKey(l2Key), l2Key, degradedKey(l2Key)),
                    Long.toString(versionTtl.getSeconds()));
        } catch (RuntimeException e) {
            log.warn("版本化失效失败，降级为仅删内容键 cacheName={} key={}", cacheName, key, e);
            try {
                redis.delete(l2Key);
            } catch (RuntimeException deleteFailure) {
                log.warn("降级删除 L2 内容键仍失败 key={}", l2Key, deleteFailure);
            }
        }
    }

    /**
     * 只清「本节点」的 L1，不触碰 L2、也不再广播——供 pub/sub 订阅者收到其他节点的失效消息时调用。
     * 为什么单独拆出？订阅者收到消息时 L2 早已被发布方删除，此处若再删 L2/再广播会造成重复操作与消息风暴。
     *
     * 清 L1 在同一本地分段锁下推进本地代数（{@link LocalBackfillGuard#invalidate}）：这是本地回填保护的
     * 失效一侧——与回填共用同一分段锁与代数，使「读出旧值 → 本节点失效 → 恢复回填」的交错被代数变化检出，
     * 旧值无法再写回 L1。锁内只做代数推进与 L1 清除，不访问网络或数据库。
     */
    public void evictLocalL1(String cacheName, String key) {
        if (!enabled) return;
        evictLocalL1Only(cacheName, key);
        if (hotSoftCache != null) hotSoftCache.invalidate(hotkey(cacheName, key));
    }

    private void evictLocalL1Only(String cacheName, String key) {
        Cache l1 = l1CacheManager != null ? l1CacheManager.getCache(cacheName) : null;
        if (l1 != null) localGuard.invalidate(cacheName, key, () -> l1.evict(key));
    }

    public void evictSoftIfHot(String cacheName, String key) {
        if (!enabled) return;
        String hotspotKey = hotkey(cacheName, key);
        if (!softEvictEnabled || hotSoftCache == null || hotKeyDetector == null || !hotKeyDetector.isHot(hotspotKey)) {
            evict(cacheName, key);
            return;
        }
        Cache l1 = l1CacheManager != null ? l1CacheManager.getCache(cacheName) : null;
        Object existing = l1 == null ? null : l1.get(key, Object.class);
        if (existing != null && hotSoftCache.getIfPresent(hotspotKey) == null) hotSoftCache.put(hotspotKey, existing);
        evictLocalL1Only(cacheName, key);
        String l2Key = l2Key(cacheName, key);
        if (isVersioned(cacheName)) invalidateVersioned(cacheName, key, l2Key);
        else {
            try { redis.delete(l2Key); }
            catch (RuntimeException e) { log.warn("L2 缓存删除失败 cacheName={} key={}", cacheName, key, e); }
        }
        recordMetric("cache.hotspot.soft.evict", cacheName);
    }

    /** 向 cache:evict:{cacheName} 频道广播失效键。广播失败不阻断写：其他节点由 L1 短 TTL 兜底收敛。 */
    private void publishEviction(String cacheName, String key) {
        try {
            redis.convertAndSend(evictChannel(cacheName), key);
        } catch (RuntimeException e) {
            log.warn("缓存失效广播失败 cacheName={} key={}", cacheName, key, e);
        }
    }

    /** 失效广播频道名。public 供订阅方拼接监听模式与解析 cacheName。 */
    public static String evictChannel(String cacheName) {
        return EVICT_CHANNEL_PREFIX + cacheName;
    }

    /**
     * L2 miss 后的互斥重建（rp-02 防击穿核心）：
     * <ol>
     *   <li>抢重建锁。抢到 → 双重检查 L2（可能已被别的线程/节点重建）→ 仍 miss 才查 DB → 回填 L2+L1（或写哨兵）→ 释放锁。</li>
     *   <li>没抢到 → 说明已有人在重建，自旋重读 L2 等它回填；命中即返回。</li>
     *   <li>自旋耗尽仍 miss（重建太慢 / Redis 抖动）→ 降级直查 DB，绝不无限等待。</li>
     * </ol>
     * 全程任何 Redis/锁异常都退回「直查 DB」，保证读路径不被缓存设施拖垮。
     */
    private <T> T rebuild(String cacheName, String key, String l2Key, Class<T> type, Supplier<T> loader, Cache l1,
                          long localEpoch) {
        if (isVersioned(cacheName)) {
            return rebuildVersioned(cacheName, key, l2Key, type, loader, l1, localEpoch);
        }
        String lockKey = LOCK_PREFIX + cacheName + ":" + key;
        String token = tryLockQuietly(lockKey);
        if (token != null) {
            try {
                // 双重检查：抢到锁后重读 L2，可能就在排队抢锁的间隙别的持锁者已重建完
                L2Result<T> recheck = readL2(l2Key, type);
                if (recheck.state() == L2State.HIT) {
                    backfillL1(cacheName, key, localEpoch, l1, recheck.value());
                    return recheck.value();
                }
                if (recheck.state() == L2State.NULL_SENTINEL) {
                    return null;
                }
                // 真正重建：只有一个请求走到这里（击穿被收敛为单次 DB 查询）
                T loaded = loader.get();
                if (loaded != null) {
                    writeL2(l2Key, loaded);
                    backfillL1(cacheName, key, localEpoch, l1, loaded);
                } else {
                    writeNullSentinel(l2Key);
                }
                return loaded;
            } finally {
                unlockQuietly(lockKey, token);
            }
        }

        // 没抢到锁：自旋重读 L2，等持锁者回填
        for (int i = 0; i < spinRetries; i++) {
            if (!sleepQuietly()) {
                break; // 被中断，停止自旋走降级
            }
            L2Result<T> retry = readL2(l2Key, type);
            if (retry.state() == L2State.HIT) {
                backfillL1(cacheName, key, localEpoch, l1, retry.value());
                return retry.value();
            }
            if (retry.state() == L2State.NULL_SENTINEL) {
                return null;
            }
        }

        // 自旋耗尽仍未见重建结果 → 降级直查 DB（不回填，交给持锁者回填，避免与锁竞争写）
        return loader.get();
    }

    /**
     * 把重建出的值按本地回填保护写回 L1：在分段锁下复核本次读路径开始时记录的本地代数，
     * 代数未变（期间无本节点失效）才写入。各回填点共用这一「受栅栏保护的 L1 写入」，
     * 避免每个调用点重复拼接 {@code commitBackfill} 样板而漏掉栅栏语义。
     * L1 为 null（如 {@code spring.cache.type=none} 或未登记的缓存名）时跳过，与各调用点原判空一致。
     */
    private void backfillL1(String cacheName, String key, long localEpoch, Cache l1, Object value) {
        if (l1 == null) return;
        String hotspotKey = hotkey(cacheName, key);
        if (l1AdmissionEnabled && hotKeyDetector != null && !hotKeyDetector.isHot(hotspotKey)) {
            recordMetric("cache.hotspot.l1.rejected", cacheName);
            return;
        }
        localGuard.commitBackfill(cacheName, key, localEpoch, () -> l1.put(key, value));
        if (l1AdmissionEnabled) recordMetric("cache.hotspot.l1.admitted", cacheName);
    }

    private void backfillL1Unconditional(String cacheName, String key, long localEpoch, Cache l1, Object value) {
        if (l1 != null) localGuard.commitBackfill(cacheName, key, localEpoch, () -> l1.put(key, value));
    }

    private static String hotkey(String cacheName, String key) { return cacheName + ":" + key; }

    private void recordMetric(String name, String cache) {
        if (meterRegistry != null) meterRegistry.counter(name, "cache", cache).increment();
    }

    /**
     * 版本化缓存的 L2 miss 重建：防击穿（抢锁后只查一次库）与版本栅栏（条件回填）叠加。
     *
     * 纪律（见 redis-version-lifecycle.md）：版本键缺失/过期/重置/不匹配 → 视为异常，
     * 降级查库但绝不回填、绝不无界重试；异常期间用有界短 TTL 降级标记限制回源/重建尝试频率。
     * 任何情况下都不把未校验内容写回内容键，故不引入 ABA。
     *
     * 版本快照的关键时序：必须在查库「之前」记录版本，再在回填时用 Lua 复核——
     * 若查库后才读版本，失效发生在查库窗口内时读到的就是失效后的新代数，会与自身匹配而
     * 把旧快照写回（栅栏形同虚设）。快照前置 + 原子复核，才能拦住「旧回源 → 提交后失效 → 恢复回填」交错。
     */
    private <T> T rebuildVersioned(String cacheName, String key, String l2Key, Class<T> type,
                                   Supplier<T> loader, Cache l1, long localEpoch) {
        // 降级标记命中：本窗口内跳过重新版本协调，直接查库返回，不回填、不重置标记。
        // 它只限制「异常期间的回源频率」，而不是用旧值放行。
        if (isDegraded(l2Key)) {
            // 窗口内每个请求都查库会打爆库：把首次查库结果写回 L1（Caffeine 全局 10s TTL，
            // 短于 degradedTtl 默认 20s，故窗口内取值不会越过降级窗口），后续请求命中 L1 不再回源。
            // 这不引入 ABA/陈旧回填：降级窗口仅在版本键不可用时进入，栅栏已判定无法校验，规格在此
            // 显式接受「降级 + 有界」语义，且写入的正是当次 loader 的 DB 结果，非旧值放行。
            T degraded = loader.get();
            if (degraded != null) {
                backfillL1Unconditional(cacheName, key, localEpoch, l1, degraded);
            }
            return degraded;
        }
        String versionKey = versionKey(l2Key);
        // 版本快照：查库前的代数，用于回填时复核是否在此期间被失效
        String version = readVersion(versionKey);
        if (version == null) {
            // 版本键缺失/过期/被重置：视为异常，查库返回但不回填，写入有界降级标记限制后续回源频率。
            // 与上方降级分支同理，把本次查库结果写回 L1，让后续请求在降级窗口内命中 L1 而非每次回源。
            setDegraded(l2Key);
            T degraded = loader.get();
            if (degraded != null) {
                backfillL1Unconditional(cacheName, key, localEpoch, l1, degraded);
            }
            return degraded;
        }
        String lockKey = LOCK_PREFIX + cacheName + ":" + key;
        String token = tryLockQuietly(lockKey);
        if (token == null) {
            // 抢不到锁：不无界重试，重读 L2 看持锁者是否已回填；否则降级查库返回、不回填
            L2Result<T> fromLockHolder = awaitVersionedBackfill(l2Key, type, key, l1, cacheName, localEpoch);
            if (fromLockHolder.state() == L2State.MISS) {
                return loader.get();
            }
            return fromLockHolder.value();
        }
        try {
            // 双重检查：抢到锁后重读 L2，可能别的持锁者已重建完
            L2Result<T> recheck = readL2(l2Key, type);
            if (recheck.state() == L2State.HIT) {
                backfillL1(cacheName, key, localEpoch, l1, recheck.value());
                return recheck.value();
            }
            if (recheck.state() == L2State.NULL_SENTINEL) {
                return null;
            }
            // 只有一个请求走到这里查库；回填与否由版本栅栏决定（version 为查库前快照）
            T loaded = loader.get();
            return fencedReturn(cacheName, key, l2Key, versionKey, version, loaded, l1, localEpoch);
        } finally {
            unlockQuietly(lockKey, token);
        }
    }

    /**
     * 版本栅栏条件回填：用 Lua 在「版本快照未变且内容键不存在」时才写入（内容或空值哨兵），
     * 命中则回填 L1；否则（版本已变/内容键已存在）返回 DB 结果但不回填。
     * 脚本执行失败同样降级查库、不回填（Redis 故障不当作版本归零放行）。
     *
     * @param version 查库前记录的版本快照，作为 ARGV[1] 传给脚本复核——脚本在内部原子地
     *                重新读取版本键与该快照比较，从而拦住查库窗口内发生的提交失效（ABA）。
     */
    private <T> T fencedReturn(String cacheName, String key, String l2Key, String versionKey, String version,
                               T loaded, Cache l1, long localEpoch) {
        String payload;
        String sentinelFlag;
        if (loaded != null) {
            try {
                payload = MAPPER.writeValueAsString(loaded);
            } catch (IOException e) {
                log.warn("版本化缓存内容序列化失败，降级查库不回填 key={}", l2Key, e);
                return loaded;
            }
            sentinelFlag = "0";
        } else {
            payload = NULL_SENTINEL;
            sentinelFlag = "1";
        }
        String result;
        try {
            result = redis.execute(BACKFILL_VERSIONED,
                    List.of(versionKey, l2Key),
                    version, payload, Long.toString(l2Ttl.getSeconds()), sentinelFlag, NULL_SENTINEL);
        } catch (RuntimeException e) {
            // 脚本执行失败：不回填、不无界重试，降级查库返回
            log.warn("版本化回填脚本执行失败，降级查库不回填 key={}", l2Key, e);
            return loaded;
        }
        if ("APPLIED".equals(result)) {
            if (loaded != null) {
                backfillL1(cacheName, key, localEpoch, l1, loaded);
            }
            return loaded;
        }
        // VERSION_CHANGED / VERSION_MISSING：版本期间发生变化或版本异常，DB 结果照常返回但不回填
        return loaded;
    }

    /**
     * 版本化缓存未抢到锁时的自旋等待：重读 L2，等持锁者回填。
     * 返回 MISS 表示自旋耗尽仍未见回填，调用方降级直查 DB（不回填）。
     * 版本栅栏下不做无界重试：窗口（spinRetries × spinMillis）耗尽即降级。
     */
    private <T> L2Result<T> awaitVersionedBackfill(String l2Key, Class<T> type, String key, Cache l1,
                                                   String cacheName, long localEpoch) {
        for (int i = 0; i < spinRetries; i++) {
            if (!sleepQuietly()) {
                return L2Result.miss(); // 被中断，停止自旋走降级
            }
            L2Result<T> retry = readL2(l2Key, type);
            if (retry.state() == L2State.HIT) {
                backfillL1(cacheName, key, localEpoch, l1, retry.value());
                return retry;
            }
            if (retry.state() == L2State.NULL_SENTINEL) {
                return retry;
            }
        }
        return L2Result.miss();
    }

    /** 读取版本键的当前代数；Redis 故障或键缺失均返回 null（按异常降级处理）。 */
    private String readVersion(String versionKey) {
        try {
            return redis.opsForValue().get(versionKey);
        } catch (RuntimeException e) {
            log.warn("版本键读取失败，降级查库不回填 versionKey={}", versionKey, e);
            return null;
        }
    }

    private String tryLockQuietly(String lockKey) {
        try {
            return distributedLock.tryLock(lockKey, lockTtlSeconds);
        } catch (RuntimeException e) {
            // Redis 故障：抢锁失败不应阻断读，返回 null 让调用方走自旋→降级直查 DB
            log.warn("缓存重建锁获取失败，降级为直查 lockKey={}", lockKey, e);
            return null;
        }
    }

    private void unlockQuietly(String lockKey, String token) {
        try {
            distributedLock.unlock(lockKey, token);
        } catch (RuntimeException e) {
            log.warn("缓存重建锁释放失败（将随 TTL 自动过期）lockKey={}", lockKey, e);
        }
    }

    /** @return true 表示正常等待完成；false 表示线程被中断（调用方应停止自旋）。 */
    private boolean sleepQuietly() {
        try {
            Thread.sleep(spinMillis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** L2 读取的三态结果：区分「命中真实值」「命中空值哨兵」「未命中」，避免用 null 混淆哨兵与 miss。 */
    private enum L2State {
        HIT, NULL_SENTINEL, MISS
    }

    private record L2Result<T>(L2State state, T value) {
        static <T> L2Result<T> hit(T value) {
            return new L2Result<>(L2State.HIT, value);
        }

        static <T> L2Result<T> nullSentinel() {
            return new L2Result<>(L2State.NULL_SENTINEL, null);
        }

        static <T> L2Result<T> miss() {
            return new L2Result<>(L2State.MISS, null);
        }
    }

    private <T> L2Result<T> readL2(String l2Key, Class<T> type) {
        try {
            String json = redis.opsForValue().get(l2Key);
            if (json == null) {
                return L2Result.miss();
            }
            if (NULL_SENTINEL.equals(json)) {
                return L2Result.nullSentinel();
            }
            return L2Result.hit(MAPPER.readValue(json, type));
        } catch (RuntimeException | IOException e) {
            // Redis 不可达或旧结构反序列化失败 → 降级为 miss，请求继续走 DB（缓存不阻断读）
            log.warn("L2 缓存读取/反序列化失败 key={}", l2Key, e);
            return L2Result.miss();
        }
    }

    private void writeL2(String l2Key, Object value) {
        try {
            redis.opsForValue().set(l2Key, MAPPER.writeValueAsString(value), l2Ttl);
        } catch (RuntimeException | IOException e) {
            log.warn("L2 缓存写入/序列化失败 key={}", l2Key, e);
        }
    }

    /** 写入空值哨兵（短 TTL）：DB 查无结果时占位，后续读命中哨兵直接返回 null、不打 DB——防穿透。 */
    private void writeNullSentinel(String l2Key) {
        try {
            redis.opsForValue().set(l2Key, NULL_SENTINEL, sentinelTtl);
        } catch (RuntimeException e) {
            log.warn("空值哨兵写入失败 key={}", l2Key, e);
        }
    }

    private String l2Key(String cacheName, String key) {
        return L2_KEY_PREFIX + cacheName + ":" + key;
    }

    /** 是否走版本栅栏：只保护帖子详情缓存，其他缓存名维持原「仅删内容键」的失效与回填逻辑。 */
    private boolean isVersioned(String cacheName) {
        return CacheNames.POST_DETAIL.equals(cacheName);
    }

    /** 版本键：内容键 + {@code :version} 后缀。 */
    private static String versionKey(String l2Key) {
        return l2Key + VERSION_SUFFIX;
    }

    /** 降级标记键：内容键 + {@code :degraded} 后缀。 */
    private static String degradedKey(String l2Key) {
        return l2Key + DEGRADED_SUFFIX;
    }

    /**
     * 是否处于降级窗口（短 TTL 标记存在）。用于限制版本异常期间的回源/重建尝试频率：
     * 命中即跳过重新版本协调，直接查库返回，而不重置标记、不回填。
     */
    private boolean isDegraded(String l2Key) {
        try {
            return Boolean.TRUE.equals(redis.hasKey(degradedKey(l2Key)));
        } catch (RuntimeException e) {
            // Redis 故障读取不到标记：不当作降级命中，正常走版本协调（其自身会再降级）
            return false;
        }
    }

    /**
     * 写入短 TTL 降级标记（幂等、不重置既有 TTL）。
     * 为什么不用无条件 SET？窗口内持续异常时，每次请求都重置标记会让它永不过期，
     * 反而失去「限制异常期间回源频率」的上界作用。仅在键不存在时写入，保留首次窗口的剩余时长。
     */
    private void setDegraded(String l2Key) {
        try {
            Boolean set = redis.opsForValue().setIfAbsent(degradedKey(l2Key), "1", degradedTtl);
            if (!Boolean.TRUE.equals(set)) {
                // 窗口内已存在标记：不重置，交给其原始 TTL 自然到期后重新评估版本键
                return;
            }
        } catch (RuntimeException e) {
            // 降级标记写入失败不影响主流程：本请求已按不回填纪律返回，后续请求会重新评估
            log.warn("降级标记写入失败 key={}", l2Key, e);
        }
    }
}
