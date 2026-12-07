package com.kuros.kurosbackend.interaction;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.*;
import com.kuros.kurosbackend.interaction.domain.PostLikeId;
import com.kuros.kurosbackend.interaction.event.*;
import com.kuros.kurosbackend.interaction.repository.PostLikeRepository;
import com.kuros.kurosbackend.interaction.service.*;
import com.kuros.kurosbackend.post.domain.CommunityPost;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.utility.MountableFile;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@Tag("rocketmq-e2e")
@EnabledIfSystemProperty(named = "kuros.it.rocketmq", matches = "true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class InteractionRocketMQWindowIntegrationTest {
    private static final String POST_ID = "10000000-0000-0000-0000-000000000001";
    private static final String IMAGE = "apache/rocketmq:5.3.1";
    private static final int NS = 9876, BROKER = 10911, FAST = 10909;
    static final org.testcontainers.containers.Network network = org.testcontainers.containers.Network.newNetwork();
    @org.testcontainers.junit.jupiter.Container static GenericContainer<?> mysql = new GenericContainer<>("mysql:8.0").withEnv("MYSQL_ROOT_PASSWORD", "test-only-password").withEnv("MYSQL_DATABASE", "kuros_test").withExposedPorts(3306).waitingFor(Wait.forLogMessage(".*ready for connections.*\\n", 2).withStartupTimeout(Duration.ofMinutes(3)));
    @org.testcontainers.junit.jupiter.Container static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379).withCreateContainerCmdModifier(cmd -> cmd.withHostConfig(HostConfig.newHostConfig().withPortBindings(new PortBinding(Ports.Binding.bindPort(16379), new ExposedPort(6379)))));
    @org.testcontainers.junit.jupiter.Container static GenericContainer<?> namesrv = new GenericContainer<>(IMAGE).withNetwork(network).withNetworkAliases("namesrv").withExposedPorts(NS).withCommand("sh", "mqnamesrv").waitingFor(Wait.forLogMessage(".*The Name Server boot success.*\\n", 1).withStartupTimeout(Duration.ofMinutes(2)));
    @org.testcontainers.junit.jupiter.Container static GenericContainer<?> broker = new GenericContainer<>(IMAGE).withNetwork(network).withNetworkAliases("broker").dependsOn(namesrv).withExposedPorts(BROKER, FAST).withEnv("NAMESRV_ADDR", "namesrv:9876").withEnv("JAVA_OPT_EXT", "-Xms512m -Xmx512m -Xmn256m").withCopyFileToContainer(MountableFile.forClasspathResource("rocketmq/broker-test.conf"), "/home/rocketmq/broker.conf").withCreateContainerCmdModifier(InteractionRocketMQWindowIntegrationTest::bindPorts).withCommand("sh", "mqbroker", "-c", "/home/rocketmq/broker.conf").waitingFor(Wait.forLogMessage(".*The broker.*boot success.*\\n", 1).withStartupTimeout(Duration.ofMinutes(3)));

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) throws Exception {
        var topic = broker.execInContainer("sh", "mqadmin", "updateTopic", "-n", "namesrv:9876", "-b", "localhost:10911", "-t", "post-interaction-topic", "-r", "4", "-w", "4");
        if (topic.getExitCode() != 0) throw new IllegalStateException(topic.getStderr());
        r.add("spring.data.redis.host", redis::getHost); r.add("spring.data.redis.port", () -> redis.getMappedPort(6379)); r.add("spring.data.redis.timeout", () -> "2s");
        r.add("spring.datasource.url", () -> "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/kuros_test?characterEncoding=UTF-8&serverTimezone=UTC");
        r.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver"); r.add("spring.datasource.username", () -> "root"); r.add("spring.datasource.password", () -> "test-only-password");
        r.add("app.interaction.async.enabled", () -> "true"); r.add("app.interaction.window.mode", () -> "window"); r.add("app.interaction.window.flush-interval-ms", () -> "50"); r.add("app.interaction.window.batch-size", () -> "10");
        r.add("spring.cloud.function.definition", () -> ""); r.add("spring.cloud.stream.rocketmq.binder.name-server", () -> namesrv.getHost() + ":" + namesrv.getMappedPort(NS));
    }
    @Autowired PostInteractionService service;
    @Autowired PostLikeRepository likes;
    @MockitoSpyBean CommunityPostRepository posts;
    @Autowired StringRedisTemplate redisTemplate;
    @MockitoSpyBean InteractionProjectionService projection;
    @MockitoSpyBean InteractionEventPublisher publisher;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test void 窗口中点赞收藏取消最终收敛() {
        String u = UUID.randomUUID().toString(); long before = count();
        service.like(POST_ID, u); service.favorite(POST_ID, u);
        await(() -> likes.existsById(new PostLikeId(u, POST_ID)) && jdbc.queryForObject("select count(*) from post_favorites where user_id=? and post_id=?", Integer.class, u, POST_ID) == 1, 60);
        service.unlike(POST_ID, u); service.unfavorite(POST_ID, u);
        await(() -> !likes.existsById(new PostLikeId(u, POST_ID)) && count() == before, 60);
    }
    @Test void 同帖状态顺序与多用户并发最终计数一致() throws Exception {
        long before = count(); String u = UUID.randomUUID().toString();
        service.submit(POST_ID, u, UUID.randomUUID().toString(), InteractionType.LIKE); service.submit(POST_ID, u, UUID.randomUUID().toString(), InteractionType.UNLIKE); service.submit(POST_ID, u, UUID.randomUUID().toString(), InteractionType.LIKE);
        List<String> users = java.util.stream.IntStream.range(0, 6).mapToObj(i -> UUID.randomUUID().toString()).toList();
        try (var pool = Executors.newFixedThreadPool(users.size())) { var gate = new CountDownLatch(1); var fs = users.stream().map(id -> pool.submit(() -> { gate.await(); service.like(POST_ID, id); return null; })).toList(); gate.countDown(); for (var f : fs) f.get(30, TimeUnit.SECONDS); }
        await(() -> likes.existsById(new PostLikeId(u, POST_ID)) && users.stream().allMatch(id -> likes.existsById(new PostLikeId(id, POST_ID))) && count() == before + users.size() + 1, 60);
    }
    @Test void 重复投递旧事件不会覆盖取消() {
        String u = UUID.randomUUID().toString(); long before = count();
        var like = new InteractionEvent(UUID.randomUUID().toString(), POST_ID, u, InteractionType.LIKE, System.currentTimeMillis());
        var unlike = new InteractionEvent(UUID.randomUUID().toString(), POST_ID, u, InteractionType.UNLIKE, System.currentTimeMillis());
        publisher.publish(like); await(() -> projection.isApplied(like), 60); publisher.publish(unlike); await(() -> projection.isApplied(unlike), 60); publisher.publish(like);
        await(() -> projection.isApplied(like) && !likes.existsById(new PostLikeId(u, POST_ID)) && count() == before, 60);
    }
    @Test void 窗口消息重复入箱保持最终一次应用() {
        String u = UUID.randomUUID().toString(); long before = count(); var e = new InteractionEvent(UUID.randomUUID().toString(), POST_ID, u, InteractionType.LIKE, System.currentTimeMillis());
        publisher.publish(e); publisher.publish(e);
        await(() -> "APPLIED".equals(jdbc.queryForObject("select status from interaction_event_inbox where operation_id=?", String.class, e.eventId())) && likes.existsById(new PostLikeId(u, POST_ID)) && count() == before + 1, 60);
    }
    // TODO: Inbox 边界需独立 harness 触发 AFTER_INBOX_COMMIT 后杀进程；窗口提交边界待增加明确 hook。当前未声称该崩溃场景通过。
    private long count() { return posts.findById(POST_ID).map(CommunityPost::getLikeCount).orElseThrow(); }
    private static void bindPorts(CreateContainerCmd cmd) { HostConfig h = cmd.getHostConfig() == null ? HostConfig.newHostConfig() : cmd.getHostConfig(); h.withPortBindings(new PortBinding(Ports.Binding.bindPort(BROKER), new ExposedPort(BROKER)), new PortBinding(Ports.Binding.bindPort(FAST), new ExposedPort(FAST))); cmd.withHostConfig(h); }
    private static void await(BooleanSupplier c, int seconds) { long until = System.currentTimeMillis() + seconds * 1000L; while (System.currentTimeMillis() < until) { if (c.getAsBoolean()) return; try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); } } throw new AssertionError("window projection did not converge"); }
}
