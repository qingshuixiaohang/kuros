package com.kuros.kurosbackend.perf;

import com.kuros.kurosbackend.interaction.event.InteractionEvent;
import com.kuros.kurosbackend.interaction.event.InteractionStreamConfig;
import com.kuros.kurosbackend.interaction.event.InteractionType;
import com.kuros.kurosbackend.interaction.service.InteractionEventInbox;
import com.kuros.kurosbackend.interaction.service.InteractionProjectionService;
import com.kuros.kurosbackend.interaction.service.InteractionWindowAggregator;
import com.kuros.kurosbackend.post.domain.CommunityPost;
import com.kuros.kurosbackend.post.domain.PostType;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 MySQL 8 + Redis 7 写路径性能对照基准（验证 PR #218 窗口写合并 + PR #222 post_id 分片并行）。
 *
 * 运行命令：
 * ./mvnw.cmd test -Dtest=InteractionWindowShardingPerfBenchmark -Dperf=true
 */
@Tag("integration")
@Tag("perf")
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@EnabledIfSystemProperty(named = "perf", matches = "true")
class InteractionWindowShardingPerfBenchmark {

    @Container
    static GenericContainer<?> mysql = new GenericContainer<>("mysql:8.0")
            .withEnv("MYSQL_ROOT_PASSWORD", "test-password")
            .withEnv("MYSQL_DATABASE", "kuros")
            .withExposedPorts(3306)
            .waitingFor(Wait.forSuccessfulCommand("mysqladmin ping -h 127.0.0.1 -uroot -ptest-password")
                    .withStartupTimeout(Duration.ofMinutes(3)));

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306)
                + "/kuros?allowPublicKeyRetrieval=true&useSSL=false&rewriteBatchedStatements=true");
        r.add("spring.datasource.username", () -> "root");
        r.add("spring.datasource.password", () -> "test-password");
        r.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        r.add("spring.datasource.hikari.maximum-pool-size", () -> "16");
        r.add("spring.data.redis.host", redis::getHost);
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired InteractionProjectionService projection;
    @Autowired CommunityPostRepository posts;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired DistributedLock distributedLock;

    @Test
    void 实测单热帖写合并与多热帖分片并行对比() throws Exception {
        // 预热 JVM、连接池与 Flyway 表结构
        warmup();

        System.out.println("[PERF] ========================================================================");
        System.out.println("[PERF] 场景 A：单热帖爆发（1 篇热帖，1,000 条混合互动：500 LIKE + 250 UNLIKE + 250 FAVORITE）");
        System.out.println("[PERF] ========================================================================");
        PerfRow hotLegacy = runSingleHotPostLegacy(1000, 4);
        PerfRow hotWindowTotal = runSingleHotPostWindow(1000, 16, 4, true);
        PerfRow hotWindowFlushOnly = runSingleHotPostWindow(1000, 16, 4, false);
        printRow(hotLegacy);
        printRow(hotWindowTotal);
        printRow(hotWindowFlushOnly);

        System.out.println("[PERF] ========================================================================");
        System.out.println("[PERF] 场景 B：多热帖并发排空（32 篇热帖，3,200 条混合互动，对比 legacy vs 1分片/1线程 vs 16分片/4线程）");
        System.out.println("[PERF] ========================================================================");
        PerfRow multiLegacy = runMultiPostLegacy(32, 100);
        PerfRow multiShard1 = runMultiPostWindow(32, 100, 1, 1);
        PerfRow multiShard16 = runMultiPostWindow(32, 100, 16, 4);
        printRow(multiLegacy);
        printRow(multiShard1);
        printRow(multiShard16);
    }

    private void warmup() {
        resetTables();
        String postId = seedPosts(1).getFirst();
        for (int i = 0; i < 20; i++) {
            projection.apply(InteractionEvent.of(postId, "warm-" + i, InteractionType.LIKE));
        }
    }

    /** 场景 A 对照：4 并发线程逐条直接投影同一热帖（真实触发 InnoDB posts 行锁竞争）。 */
    private PerfRow runSingleHotPostLegacy(int totalEvents, int threads) throws Exception {
        resetTables();
        String postId = seedPosts(1).getFirst();
        List<InteractionEvent> events = buildMixedEvents(List.of(postId), totalEvents);

        long commitsBefore = mysqlStatus("Com_commit");
        long lockWaitsBefore = mysqlStatus("Innodb_row_lock_waits");
        long lockTimeBefore = mysqlStatus("Innodb_row_lock_time");
        long redisBefore = redisCommands();

        long started = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            int totalGroups = totalEvents / 4;
            int groupsPerThread = (totalGroups + threads - 1) / threads;
            for (int t = 0; t < threads; t++) {
                int from = t * groupsPerThread * 4;
                int to = Math.min(totalEvents, (t + 1) * groupsPerThread * 4);
                if (from >= to) continue;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = from; i < to; i++) {
                        projection.apply(events.get(i));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(120, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        long wallMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        verifyMixedOutcome(List.of(postId), totalEvents);

        return new PerfRow(
                "A-legacy(4线程直写同热帖)",
                totalEvents, wallMs,
                totalEvents * 1000L / wallMs,
                mysqlStatus("Com_commit") - commitsBefore,
                mysqlStatus("Innodb_row_lock_waits") - lockWaitsBefore,
                mysqlStatus("Innodb_row_lock_time") - lockTimeBefore,
                redisCommands() - redisBefore
        );
    }

    /** 场景 A 实验组：窗口聚合（includeAppend=true 计入入箱+聚合全成本；false 仅计聚合投影阶段）。 */
    private PerfRow runSingleHotPostWindow(int totalEvents, int shardCount, int workerThreads, boolean includeAppend) {
        resetTables();
        String postId = seedPosts(1).getFirst();
        List<InteractionEvent> events = buildMixedEvents(List.of(postId), totalEvents);
        InteractionEventInbox inbox = new InteractionEventInbox(jdbc, shardCount, 500);
        ThreadPoolTaskExecutor executor = InteractionStreamConfig.interactionWindowExecutor(workerThreads, shardCount);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        InteractionWindowAggregator aggregator = new InteractionWindowAggregator(
                inbox, projection, distributedLock, executor, 500, 30, 3, "window", meters);
        try {
            if (!includeAppend) {
                for (InteractionEvent e : events) inbox.append(e);
            }
            long commitsBefore = mysqlStatus("Com_commit");
            long lockWaitsBefore = mysqlStatus("Innodb_row_lock_waits");
            long lockTimeBefore = mysqlStatus("Innodb_row_lock_time");
            long redisBefore = redisCommands();

            long started = System.nanoTime();
            if (includeAppend) {
                for (InteractionEvent e : events) inbox.append(e);
            }
            aggregator.flush();
            long wallMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
            assertThat(inbox.pendingCount()).isZero();
            verifyMixedOutcome(List.of(postId), totalEvents);

            return new PerfRow(
                    includeAppend ? "A-window(入箱+聚合总计)" : "A-window(仅窗口投影阶段)",
                    totalEvents, wallMs,
                    totalEvents * 1000L / wallMs,
                    mysqlStatus("Com_commit") - commitsBefore,
                    mysqlStatus("Innodb_row_lock_waits") - lockWaitsBefore,
                    mysqlStatus("Innodb_row_lock_time") - lockTimeBefore,
                    redisCommands() - redisBefore
            );
        } finally {
            executor.shutdown();
        }
    }

    /** 场景 B 对照：32 篇热帖，3,200 条事件逐条投影。 */
    private PerfRow runMultiPostLegacy(int postCount, int eventsPerPost) {
        resetTables();
        List<String> postIds = seedPosts(postCount);
        int totalEvents = postCount * eventsPerPost;
        List<InteractionEvent> events = buildMixedEvents(postIds, totalEvents);

        long commitsBefore = mysqlStatus("Com_commit");
        long lockWaitsBefore = mysqlStatus("Innodb_row_lock_waits");
        long lockTimeBefore = mysqlStatus("Innodb_row_lock_time");
        long redisBefore = redisCommands();

        long started = System.nanoTime();
        for (InteractionEvent e : events) {
            projection.apply(e);
        }
        long wallMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        verifyMixedOutcome(postIds, totalEvents);

        return new PerfRow(
                "B-legacy(32帖逐条投影)",
                totalEvents, wallMs,
                totalEvents * 1000L / wallMs,
                mysqlStatus("Com_commit") - commitsBefore,
                mysqlStatus("Innodb_row_lock_waits") - lockWaitsBefore,
                mysqlStatus("Innodb_row_lock_time") - lockTimeBefore,
                redisCommands() - redisBefore
        );
    }

    /** 场景 B 实验：32 篇热帖，3,200 条已入箱事件对比 1分片/1线程 vs 16分片/4线程排空。 */
    private PerfRow runMultiPostWindow(int postCount, int eventsPerPost, int shardCount, int workerThreads) {
        resetTables();
        List<String> postIds = seedPosts(postCount);
        int totalEvents = postCount * eventsPerPost;
        List<InteractionEvent> events = buildMixedEvents(postIds, totalEvents);
        InteractionEventInbox inbox = new InteractionEventInbox(jdbc, shardCount, 500);
        for (InteractionEvent e : events) inbox.append(e);

        ThreadPoolTaskExecutor executor = InteractionStreamConfig.interactionWindowExecutor(workerThreads, shardCount);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        InteractionWindowAggregator aggregator = new InteractionWindowAggregator(
                inbox, projection, distributedLock, executor, 500, 30, 3, "window", meters);
        try {
            long commitsBefore = mysqlStatus("Com_commit");
            long lockWaitsBefore = mysqlStatus("Innodb_row_lock_waits");
            long lockTimeBefore = mysqlStatus("Innodb_row_lock_time");
            long redisBefore = redisCommands();

            long started = System.nanoTime();
            aggregator.flush();
            long wallMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
            assertThat(inbox.pendingCount()).isZero();
            verifyMixedOutcome(postIds, totalEvents);

            return new PerfRow(
                    String.format("B-window(shard=%d,worker=%d)", shardCount, workerThreads),
                    totalEvents, wallMs,
                    totalEvents * 1000L / wallMs,
                    mysqlStatus("Com_commit") - commitsBefore,
                    mysqlStatus("Innodb_row_lock_waits") - lockWaitsBefore,
                    mysqlStatus("Innodb_row_lock_time") - lockTimeBefore,
                    redisCommands() - redisBefore
            );
        } finally {
            executor.shutdown();
        }
    }

    /**
     * 构造每 4 条为一组确定性混合负载（每组 2 条 LIKE + 1 条 UNLIKE 抵消其中 1 个用户 + 1 条 FAVORITE）：
     * 最终净结果恒为：总 events = 4k，有效 like = k，有效 favorite = k，operations = 4k。
     * 注意同用户的 LIKE 与 UNLIKE 保持因果顺序，确保多线程 legacy 不因同用户乱序导致断言偏差。
     */
    private List<InteractionEvent> buildMixedEvents(List<String> postIds, int totalEvents) {
        assertThat(totalEvents % 4).isZero();
        List<InteractionEvent> events = new ArrayList<>(totalEvents);
        int groups = totalEvents / 4;
        for (int g = 0; g < groups; g++) {
            String postId = postIds.get(g % postIds.size());
            String userKeep = "u-keep-" + g;
            String userCancel = "u-cancel-" + g;
            long ts = 1_700_000_000_000L + g * 10L;
            events.add(new InteractionEvent(UUID.randomUUID().toString(), postId, userKeep, InteractionType.LIKE, ts));
            events.add(new InteractionEvent(UUID.randomUUID().toString(), postId, userCancel, InteractionType.LIKE, ts + 1));
            events.add(new InteractionEvent(UUID.randomUUID().toString(), postId, userCancel, InteractionType.UNLIKE, ts + 2));
            events.add(new InteractionEvent(UUID.randomUUID().toString(), postId, userKeep, InteractionType.FAVORITE, ts + 3));
        }
        return events;
    }

    private void verifyMixedOutcome(List<String> postIds, int totalEvents) {
        int expectedNet = totalEvents / 4;
        Long ops = jdbc.queryForObject("select count(*) from interaction_operations", Long.class);
        Long likes = jdbc.queryForObject("select count(*) from post_likes", Long.class);
        Long favs = jdbc.queryForObject("select count(*) from post_favorites", Long.class);
        long likeSum = postIds.stream()
                .mapToLong(id -> Objects.requireNonNull(jdbc.queryForObject("select like_count from posts where id = ?", Long.class, id)))
                .sum();
        long favSum = postIds.stream()
                .mapToLong(id -> Objects.requireNonNull(jdbc.queryForObject("select favorite_count from posts where id = ?", Long.class, id)))
                .sum();
        assertThat(ops).isEqualTo(totalEvents);
        assertThat(likes).isEqualTo(expectedNet);
        assertThat(favs).isEqualTo(expectedNet);
        assertThat(likeSum).isEqualTo(expectedNet);
        assertThat(favSum).isEqualTo(expectedNet);
    }

    private List<String> seedPosts(int count) {
        List<String> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            CommunityPost saved = posts.save(CommunityPost.publish(
                    UUID.randomUUID().toString(), PostType.GUIDE, "perf", "perf-" + i, "ex", "body", LocalDateTime.now()));
            ids.add(saved.getId());
        }
        return ids;
    }

    private void resetTables() {
        jdbc.update("delete from interaction_event_inbox");
        jdbc.update("delete from interaction_failures");
        jdbc.update("delete from interaction_operations");
        jdbc.update("delete from post_likes");
        jdbc.update("delete from post_favorites");
        Objects.requireNonNull(redisTemplate.getConnectionFactory()).getConnection().serverCommands().flushDb();
    }

    private long mysqlStatus(String name) {
        return Objects.requireNonNull(jdbc.queryForObject(
                "show global status like ?", (rs, n) -> Long.parseLong(rs.getString(2)), name));
    }

    private long redisCommands() {
        Properties info = redisTemplate.execute((RedisConnection conn) -> conn.serverCommands().info("stats"));
        if (info == null || info.getProperty("total_commands_processed") == null) return 0L;
        return Long.parseLong(info.getProperty("total_commands_processed"));
    }

    private void printRow(PerfRow r) {
        System.out.printf("[PERF] %-30s | events=%4d | wall=%5dms | tps=%6d ev/s | Com_commit=%5d | rowLockWaits=%4d | rowLockMs=%5d | redisCmds=%6d%n",
                r.label, r.events, r.wallMs, r.throughput, r.commits, r.lockWaits, r.lockWaitMs, r.redisCommands);
    }

    private record PerfRow(String label, int events, long wallMs, long throughput,
                           long commits, long lockWaits, long lockWaitMs, long redisCommands) { }
}
