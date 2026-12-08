package com.kuros.kurosbackend.shared.cache;

import com.kuros.kurosbackend.interaction.event.InteractionStreamConfig;
import com.kuros.kurosbackend.interaction.event.InteractionWindowSettingsValidator;
import com.kuros.kurosbackend.interaction.redis.InteractionRedisStore;
import com.kuros.kurosbackend.interaction.service.InteractionCrashPoint;
import com.kuros.kurosbackend.interaction.service.InteractionEventInbox;
import com.kuros.kurosbackend.interaction.service.InteractionInboxCleanup;
import com.kuros.kurosbackend.interaction.service.InteractionProjectionService;
import com.kuros.kurosbackend.interaction.service.InteractionWindowAggregator;
import com.kuros.kurosbackend.interaction.service.RedisPostInteractionCountReader;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import com.kuros.kurosbackend.shared.config.CacheConfig;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 零 Docker 的 Spring DI 装配冒烟单测：
 * 覆盖核心缓存与互动窗口分片 Bean 在异步 + 热点治理全开启条件下的真实 Spring 注入装配，
 * 提前拦住多构造函数缺 @Autowired 或非静态 @Bean 引发的启动循环依赖（不连 MySQL/Redis/RocketMQ）。
 */
class InteractionAndCacheWiringUnitTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(
                    StubInfraConfig.class,
                    CacheConfig.class,
                    HotKeyDetector.class,
                    TwoLevelCache.class,
                    RedisPostInteractionCountReader.class,
                    InteractionEventInbox.class,
                    InteractionInboxCleanup.class,
                    InteractionWindowAggregator.class,
                    InteractionWindowSettingsValidator.class,
                    NoBrokerInteractionStreamConfig.class
            )
            .withPropertyValues(
                    "spring.cache.type=caffeine",
                    "app.cache.hotspot.enabled=true",
                    "app.cache.hotspot.decay-interval-ms=0",
                    "app.cache.hotspot.l1-admission-enabled=true",
                    "app.cache.hotspot.soft-evict-enabled=true",
                    "app.interaction.async.enabled=true",
                    "app.interaction.window.mode=window",
                    "app.interaction.window.shard-count=16",
                    "app.interaction.window.worker-threads=4",
                    "spring.cloud.stream.rocketmq.binder.name-server=127.0.0.1:9876"
            );

    @Test
    void 缓存热点治理与互动分片聚合Bean在Spring容器中无循环依赖且装配成功() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(HotKeyDetector.class);
            assertThat(context).hasSingleBean(TwoLevelCache.class);
            assertThat(context).hasSingleBean(RedisPostInteractionCountReader.class);
            assertThat(context).hasSingleBean(InteractionEventInbox.class);
            assertThat(context).hasSingleBean(InteractionWindowAggregator.class);
            assertThat(context).hasSingleBean(InteractionWindowSettingsValidator.class);
            assertThat(context).hasSingleBean(InteractionInboxCleanup.class);
            assertThat(context).hasBean("interactionWindowExecutor");
            assertThat(context.getBean("interactionWindowExecutor")).isInstanceOf(ThreadPoolTaskExecutor.class);
        });
    }

    @Configuration
    static class StubInfraConfig {
        @Bean
        JdbcTemplate jdbcTemplate() {
            return mock(JdbcTemplate.class);
        }

        @Bean
        StringRedisTemplate stringRedisTemplate() {
            return mock(StringRedisTemplate.class);
        }

        @Bean
        DistributedLock distributedLock() {
            return mock(DistributedLock.class);
        }

        @Bean
        InteractionRedisStore interactionRedisStore() {
            return mock(InteractionRedisStore.class);
        }

        @Bean
        CommunityPostRepository communityPostRepository() {
            return mock(CommunityPostRepository.class);
        }

        @Bean
        InteractionProjectionService interactionProjectionService() {
            return mock(InteractionProjectionService.class);
        }

        @Bean
        InteractionCrashPoint interactionCrashPoint() {
            return mock(InteractionCrashPoint.class);
        }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    /** 复用 InteractionStreamConfig 真实构造与 static interactionWindowExecutor，仅桩掉需连 Broker 的 consumer。 */
    static class NoBrokerInteractionStreamConfig extends InteractionStreamConfig {
        NoBrokerInteractionStreamConfig(
                InteractionEventInbox inbox,
                InteractionWindowAggregator aggregator,
                InteractionCrashPoint crashPoint,
                @org.springframework.beans.factory.annotation.Value("${app.interaction.window.mode:legacy}") String mode) {
            super(inbox, aggregator, crashPoint, mode);
        }

        @Override
        public DefaultMQPushConsumer interactionConsumer(
                InteractionProjectionService projection,
                @org.springframework.beans.factory.annotation.Value("${spring.cloud.stream.rocketmq.binder.name-server}") String nameserver) {
            return mock(DefaultMQPushConsumer.class);
        }
    }
}
