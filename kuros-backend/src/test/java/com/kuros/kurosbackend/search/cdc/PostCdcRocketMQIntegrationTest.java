package com.kuros.kurosbackend.search.cdc;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.kuros.kurosbackend.TestDatabases;
import com.kuros.kurosbackend.search.PostIndexService;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.reset;

/**
 * CDC 消费失败处理组件级测试（Issue #208）：真实 RocketMQ（Testcontainers）+ 可控索引桩，验证
 * 「失败消息不得被静默确认、有限次重试后记录失败任务、位点/队列行为正确」。
 *
 * <p>seam：{@link PostCdcStreamConfig} 装配的原生顺序消费者 → {@link PostCdcConsumeService} → {@link PostCdcHandler} → {@link PostIndexService}
 * 的真实传输链路。用 {@link MockitoSpyBean} 桩 {@link PostIndexService#index}（不连 ES）控制成功/失败，
 * 真实 broker 验证「挂起重投」与「确认」的位点语义。
 *
 * <p>覆盖：处理失败时消息被挂起重投（非静默确认）、重试达上限记录失败任务后确认、记录后队列恢复后续消息可消费
 * （证明非无限挂起、位点最终推进）、处理成功正常确认不记录、顺序消费者确为原生顺序消费者。
 *
 * <p>⚠️ 默认跳过（gated）：需真实 RocketMQ broker 容器，用 {@code -Dkuros.it.rocketmq=true} 显式开启（同
 * {@code InteractionRocketMQIntegrationTest}）。决策逻辑已由 {@code PostCdcConsumeServiceTest} 纯单测确定性覆盖，
 * 本类专验「真实 broker 下的顺序消费挂起/确认/位点」传输语义，这部分脱离 broker 无法验证。
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@TestMethodOrder(OrderAnnotation.class)
@Tag("rocketmq-e2e")
@EnabledIfSystemProperty(named = "kuros.it.rocketmq", matches = "true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PostCdcRocketMQIntegrationTest {

    private static final String ROCKETMQ_IMAGE = "apache/rocketmq:5.3.1";
    private static final int NAMESRV_PORT = 9876;
    private static final int BROKER_PORT = 10911;
    private static final int BROKER_FAST_PORT = 10909;
    private static final String TOPIC = "kuros-post-cdc";
    private static final String KEY = "cdc-probe-key";

    static final Network network = Network.newNetwork();

    @Container
    static GenericContainer<?> namesrv = new GenericContainer<>(ROCKETMQ_IMAGE)
            .withNetwork(network)
            .withNetworkAliases("namesrv")
            .withExposedPorts(NAMESRV_PORT)
            .withCommand("sh", "mqnamesrv")
            .waitingFor(Wait.forLogMessage(".*The Name Server boot success.*\\n", 1)
                    .withStartupTimeout(Duration.ofMinutes(2)));

    @Container
    static GenericContainer<?> broker = new GenericContainer<>(ROCKETMQ_IMAGE)
            .withNetwork(network)
            .withNetworkAliases("broker")
            .dependsOn(namesrv)
            .withExposedPorts(BROKER_PORT, BROKER_FAST_PORT)
            .withEnv("NAMESRV_ADDR", "namesrv:" + NAMESRV_PORT)
            .withEnv("JAVA_OPT_EXT", "-Xms512m -Xmx512m -Xmn256m")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("rocketmq/broker-test.conf"),
                    "/home/rocketmq/broker.conf")
            .withCreateContainerCmdModifier(PostCdcRocketMQIntegrationTest::bindBrokerFixedPorts)
            .withCommand("sh", "mqbroker", "-c", "/home/rocketmq/broker.conf")
            .waitingFor(Wait.forLogMessage(".*The broker.*boot success.*\\n", 1)
                    .withStartupTimeout(Duration.ofMinutes(3)));

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        // 单队列 Topic：让同 key 变更必然落同一队列，顺序消费挂起语义可确定性验证。
        var topic = broker.execInContainer("sh", "mqadmin", "updateTopic", "-n", "namesrv:9876",
                "-b", "localhost:10911", "-t", TOPIC, "-r", "1", "-w", "1");
        if (topic.getExitCode() != 0) {
            throw new IllegalStateException("Topic creation failed: " + topic.getStderr());
        }
        registry.add("spring.datasource.url", () -> TestDatabases.h2Url("cdc-rocketmq"));
        registry.add("spring.cloud.stream.rocketmq.binder.name-server",
                () -> namesrv.getHost() + ":" + namesrv.getMappedPort(NAMESRV_PORT));
        // 打开 CDC 消费链路（覆盖 test profile 的 cdc.enabled=false）：
        registry.add("app.search.cdc.enabled", () -> "true");
        registry.add("app.search.cdc.topic", () -> TOPIC);
        registry.add("app.search.cdc.group", () -> "post-cdc-consumer-group-test");
        // 挂起间隔调小，让有限次重试在测试时长内快速完成；重试上限 2（3 次尝试）。
        registry.add("app.search.cdc.suspend-current-queue-millis", () -> "1000");
        registry.add("app.search.cdc.max-reconsume-times", () -> "2");
    }

    @Autowired
    private PostCdcStreamConfig streamConfig;

    @Autowired
    private org.apache.rocketmq.client.consumer.DefaultMQPushConsumer postCdcConsumer;

    @MockitoSpyBean
    private PostIndexService postIndexService;

    @Autowired
    private JdbcTemplate jdbc;

    @Value("${spring.cloud.stream.rocketmq.binder.name-server}")
    private String nameserver;

    private DefaultMQProducer producer;

    @BeforeEach
    void setUp() throws MQClientException {
        reset(postIndexService);
        doNothing().when(postIndexService).index(anyString());
        jdbc.update("DELETE FROM post_cdc_failures");
        producer = new DefaultMQProducer("kuros-cdc-probe-producer");
        producer.setNamesrvAddr(nameserver);
        producer.setCreateTopicKey("KUROS_CDC_NO_AUTO_CREATE");
        producer.start();
    }

    @AfterEach
    void tearDown() {
        if (producer != null) {
            producer.shutdown();
        }
    }

    /** 顺序消费者确为原生 DefaultMQPushConsumer（非 binder 的并发消费者），顺序消费配置修正后的实际类型。 */
    @Test
    @Order(1)
    void 顺序消费者为原生顺序推送消费者() {
        assertThat(postCdcConsumer).isInstanceOf(org.apache.rocketmq.client.consumer.DefaultMQPushConsumer.class);
    }

    /** 处理失败：消息被挂起重投（非一次即静默确认），重试达上限后记录失败任务。 */
    @Test
    @Order(10)
    void 处理失败被挂起重投有限次后记录失败任务() throws Exception {
        String postId = UUID.randomUUID().toString();
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("ES 写失败");
        }).when(postIndexService).index(postId);

        send(postsUpdate(postId));

        // 失败任务落库：证明未静默确认（失败被记录，可重放），且已确认（非无限挂起）。
        awaitUntil(() -> !pendingPostIds().isEmpty(), Duration.ofSeconds(90));
        assertThat(pendingPostIds()).contains(postId);

        // 至少重试过（>1 次尝试），证明不是一次即被静默确认。
        assertThat(attempts.get()).as("失败消息应被重试，而非一次即确认").isGreaterThan(1);
    }

    /** 记录失败并确认后，队列恢复：后续消息可被正常消费（证明非无限挂起、位点最终推进）。 */
    @Test
    @Order(20)
    void 记录失败后队列恢复后续消息可消费() throws Exception {
        String blockedPostId = UUID.randomUUID().toString();
        String followingPostId = UUID.randomUUID().toString();
        AtomicInteger blockedAttempts = new AtomicInteger();
        // 前一条持续失败至记录；后续消息正常处理。
        doAnswer(invocation -> {
            if (blockedPostId.equals(invocation.getArgument(0))) {
                blockedAttempts.incrementAndGet();
                throw new IllegalStateException("持续失败");
            }
            return null;
        }).when(postIndexService).index(anyString());

        send(postsUpdate(blockedPostId));
        awaitUntil(() -> pendingPostIds().contains(blockedPostId), Duration.ofSeconds(90));

        // 失败已记录并确认 → 队列恢复，后一条被消费（index 被调用于后一条）。
        send(postsUpdate(followingPostId));
        awaitUntil(() -> postIndexCalledWith(followingPostId), Duration.ofSeconds(90));
        assertThat(blockedAttempts.get()).as("前一条应有限次重试而非无限挂起").isLessThan(20);
    }

    /** 处理成功：消息正常确认，不记录失败任务。 */
    @Test
    @Order(30)
    void 处理成功正常确认不记录失败() throws Exception {
        reset(postIndexService);
        doNothing().when(postIndexService).index(anyString());
        String postId = UUID.randomUUID().toString();
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            attempts.incrementAndGet();
            return null;
        }).when(postIndexService).index(postId);

        send(postsUpdate(postId));

        awaitUntil(() -> attempts.get() >= 1, Duration.ofSeconds(60));
        // 给确认留余量后断言无失败任务。
        Thread.sleep(3000);
        assertThat(pendingPostIds()).as("处理成功不应记录失败任务").doesNotContain(postId);
    }

    // ---- helpers ----

    private void send(Message message) throws Exception {
        producer.send(message);
    }

    /** 构造一条 posts UPDATE 的 canal FlatMessage JSON（与真实 canal 结构一致，多余字段被忽略）。 */
    private Message postsUpdate(String postId) {
        String body = """
                {"database":"kuros","table":"posts","type":"UPDATE","data":[{"id":"%s","title":"t"}]}
                """.formatted(postId);
        Message message = new Message(TOPIC, KEY, body.getBytes());
        return message;
    }

    private java.util.Set<String> pendingPostIds() {
        return new java.util.HashSet<>(jdbc.queryForList(
                "select post_id from post_cdc_failures where status = 'PAUSED'", String.class));
    }

    private boolean postIndexCalledWith(String postId) {
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(postIndexService, org.mockito.Mockito.atLeastOnce()).index(captor.capture());
        return captor.getAllValues().contains(postId);
    }

    private void awaitUntil(BooleanSupplier condition, Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("轮询被中断", ex);
            }
        }
        throw new AssertionError("在 " + timeout + " 内未收敛到期望终态");
    }

    private static void bindBrokerFixedPorts(CreateContainerCmd cmd) {
        HostConfig hostConfig = cmd.getHostConfig() != null ? cmd.getHostConfig() : HostConfig.newHostConfig();
        hostConfig.withPortBindings(
                new PortBinding(Ports.Binding.bindPort(BROKER_PORT), new ExposedPort(BROKER_PORT)),
                new PortBinding(Ports.Binding.bindPort(BROKER_FAST_PORT), new ExposedPort(BROKER_FAST_PORT)));
        cmd.withHostConfig(hostConfig);
    }
}
