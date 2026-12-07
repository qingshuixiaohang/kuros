package com.kuros.kurosbackend.interaction.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kuros.kurosbackend.interaction.service.InteractionProjectionService;
import com.kuros.kurosbackend.interaction.service.InteractionEventInbox;
import com.kuros.kurosbackend.interaction.service.InteractionWindowAggregator;
import com.kuros.kurosbackend.interaction.service.InteractionCrashPoint;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerOrderly;
import org.apache.rocketmq.client.exception.MQClientException;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.RejectedExecutionException;

@Configuration
@ConditionalOnProperty(name = "app.interaction.async.enabled", havingValue = "true")
public class InteractionStreamConfig {
    private final InteractionEventInbox inbox;
    private final InteractionWindowMode windowMode;
    private final InteractionWindowAggregator aggregator;
    private final InteractionCrashPoint crashPoint;

    public InteractionStreamConfig(InteractionEventInbox inbox, InteractionWindowAggregator aggregator, InteractionCrashPoint crashPoint, @Value("${app.interaction.window.mode:legacy}") String mode) {
        this.inbox = inbox;
        this.aggregator = aggregator;
        this.crashPoint = crashPoint;
        this.windowMode = InteractionWindowMode.parse(mode);
    }

    @Bean(name = "interactionWindowExecutor")
    public static ThreadPoolTaskExecutor interactionWindowExecutor(
            @Value("${app.interaction.window.worker-threads:4}") int workerThreads,
            @Value("${app.interaction.window.shard-count:16}") int shardCount) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(workerThreads);
        executor.setMaxPoolSize(workerThreads);
        executor.setQueueCapacity(Math.max(shardCount, workerThreads * 2));
        executor.setThreadNamePrefix("interaction-window-worker-");
        executor.setRejectedExecutionHandler((task, pool) -> {
            if (pool.isShutdown()) throw new RejectedExecutionException("interaction window executor is shut down");
            task.run();
        });
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    @Bean(destroyMethod = "shutdown")
    public DefaultMQPushConsumer interactionConsumer(InteractionProjectionService projection,
            @Value("${spring.cloud.stream.rocketmq.binder.name-server}") String nameserver) throws MQClientException {
        return newInteractionConsumer(projection, this.inbox, nameserver);
    }

    /** 新建消费者实例但不注册为 Bean；供集成测试在 Broker 侧清理消息后重建消费链路。 */
    public DefaultMQPushConsumer newInteractionConsumer(InteractionProjectionService projection, InteractionEventInbox inbox,
            String nameserver) throws MQClientException {
        var consumer = new DefaultMQPushConsumer("interaction-consumer-group");
        consumer.setNamesrvAddr(nameserver);
        consumer.subscribe("post-interaction-topic", "*");
        consumer.setMaxReconsumeTimes(Integer.MAX_VALUE);
        var mapper = new ObjectMapper();
        consumer.registerMessageListener((MessageListenerOrderly) (messages, context) -> {
            for (var message : messages) {
                InteractionEvent event = null;
                try {
                    event = mapper.readValue(message.getBody(), InteractionEvent.class);
                    if (windowMode != InteractionWindowMode.LEGACY) {
                        inbox.append(event);
                        crashPoint.reached(InteractionCrashPoint.AFTER_INBOX_COMMIT, event.eventId());
                        // append 已提交即可安全 ack；drain 的即时 flush 是尽力而为，失败由定时聚合器重试。
                        if (windowMode == InteractionWindowMode.DRAIN) {
                            try {
                                aggregator.flushPost(event.postId());
                            } catch (Exception flushFailure) {
                                LoggerFactory.getLogger(InteractionStreamConfig.class)
                                        .warn("drain 即时刷新失败，保留 PENDING 等待定时重试: operationId={}", event.eventId(), flushFailure);
                            }
                        }
                        continue;
                    }
                    if (projection.isPostBlocked(event.postId())) {
                        return ConsumeOrderlyStatus.SUSPEND_CURRENT_QUEUE_A_MOMENT;
                    }
                    projection.apply(event);
                } catch (Exception failure) {
                    LoggerFactory.getLogger(InteractionStreamConfig.class).warn("互动消息消费失败: {}", message.getMsgId(), failure);
                    if (event != null) {
                        try {
                            if (projection.isApplied(event)) {
                                continue;
                            }
                        } catch (Exception ignored) {
                            // 数据库不可用时不能确认提交结果。
                        }
                    }
                    if (windowMode == InteractionWindowMode.LEGACY && event != null && message.getReconsumeTimes() >= 3) {
                        try {
                            projection.recordFailure(event, failure.getClass().getName());
                        } catch (Exception recordingFailure) {
                            LoggerFactory.getLogger(InteractionStreamConfig.class).warn("无法保存失败任务: {}", message.getMsgId(), recordingFailure);
                        }
                    }
                    return ConsumeOrderlyStatus.SUSPEND_CURRENT_QUEUE_A_MOMENT;
                }
            }
            return ConsumeOrderlyStatus.SUCCESS;
        });
        consumer.start();
        return consumer;
    }

    public DefaultMQPushConsumer newInteractionConsumer(InteractionProjectionService projection, String nameserver) throws MQClientException {
        return newInteractionConsumer(projection, inbox, nameserver);
    }
}
