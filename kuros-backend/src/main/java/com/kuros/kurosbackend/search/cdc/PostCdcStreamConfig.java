package com.kuros.kurosbackend.search.cdc;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerOrderly;
import org.apache.rocketmq.client.exception.MQClientException;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * CDC 消费装配（Issue #208，失败记录与重放）：用**原生顺序消费者**取代原来的 Spring Cloud Stream function 绑定，
 * 使「索引处理失败不得静默确认」真正落地。
 *
 * <p>为什么从 Spring Cloud Stream 迁到原生 {@link DefaultMQPushConsumer}（同 #11 {@code InteractionStreamConfig} 的既有迁移）：
 * 隔离核对（{@code cdc-consumer-failure-audit.md}）证实，Spring Cloud Stream 的 RocketMQ binder 走 push 路径
 * （{@code RocketMQInboundChannelAdapter}），其 {@code consumeMessage} 的 catch 块**无条件返回成功状态**：
 * 业务异常被吞、消息被确认、位点前进，既不重投也不进死信，`max-attempts` 只覆盖「投递给函数」的封装阶段、
 * 不覆盖函数体。该路径没有「返回挂起」的钩子，无法满足「失败挂起重投」的决策。
 * 互动侧已迁到原生消费者获得挂起语义，CDC 复用同一模式。
 *
 * <p>原生顺序消费者注册 {@link MessageListenerOrderly}，返回 {@link ConsumeOrderlyStatus#SUSPEND_CURRENT_QUEUE_A_MOMENT}
 * 即挂起当前队列等待重投——这正是「有限次数自动重试」的载体。判定逻辑（何时挂起、何时记失败、何时确认）
 * 收敛在 {@link PostCdcConsumeService}，本类只做「JSON→{@link FlatMessage}→{@link ConsumeStatus}→RocketMQ 状态」的适配。
 *
 * <p>顺序消费前提（compose 已满足）：canal 用 {@code partitionHash(kuros\.posts:id / post_tags:post_id)}
 * 让同帖变更落同队列，叠加 orderly 单线程串行，同帖变更严格按 binlog 序应用。
 *
 * <p>与 {@code spring.cloud.function.definition} 的耦合已解除：本类不再提供 function bean，
 * prod 的 function.definition 同步移除 postCdcConsumer（见 application.properties），test profile 本就置空。
 */
@Configuration
@ConditionalOnProperty(name = "app.search.cdc.enabled", havingValue = "true")
public class PostCdcStreamConfig {

    static final String TOPIC_PROPERTY = "app.search.cdc.topic";
    static final String GROUP_PROPERTY = "app.search.cdc.group";
    static final String SUSPEND_MILLIS_PROPERTY = "app.search.cdc.suspend-current-queue-millis";
    private static final long DEFAULT_SUSPEND_MILLIS = 15_000L;

    @Bean(destroyMethod = "shutdown")
    public DefaultMQPushConsumer postCdcConsumer(PostCdcConsumeService consumeService,
                                                  @Value("${spring.cloud.stream.rocketmq.binder.name-server}") String nameserver,
                                                  @Value("${" + TOPIC_PROPERTY + "}") String topic,
                                                  @Value("${" + GROUP_PROPERTY + "}") String group,
                                                  @Value("${" + SUSPEND_MILLIS_PROPERTY + ":" + DEFAULT_SUSPEND_MILLIS + "}") long suspendMillis)
            throws MQClientException {
        return newPostCdcConsumer(consumeService, nameserver, topic, group, suspendMillis);
    }

    /** 新建消费者实例但不注册为 Bean；供集成测试在 Broker 侧清理/重建 Topic 后重建消费链路。 */
    public DefaultMQPushConsumer newPostCdcConsumer(PostCdcConsumeService consumeService,
                                                    String nameserver, String topic, String group)
            throws MQClientException {
        return newPostCdcConsumer(consumeService, nameserver, topic, group, DEFAULT_SUSPEND_MILLIS);
    }

    public DefaultMQPushConsumer newPostCdcConsumer(PostCdcConsumeService consumeService,
                                                    String nameserver, String topic, String group, long suspendMillis)
            throws MQClientException {
        var consumer = new DefaultMQPushConsumer(group);
        consumer.setNamesrvAddr(nameserver);
        consumer.subscribe(topic, "*");
        // 挂起间隔：返回 SUSPEND 后等待多久再重投。默认同 RocketMQ 的 15s，可配置（测试调小以快速观察有限重试）。
        consumer.setSuspendCurrentQueueTimeMillis(suspendMillis);
        // 顺序消费：不设重投上限，靠监听器返回 SUSPEND 显式挂起/重投，而非依赖 broker 的死信/退避。
        consumer.setMaxReconsumeTimes(Integer.MAX_VALUE);
        var mapper = new ObjectMapper();
        consumer.registerMessageListener((MessageListenerOrderly) (messages, context) -> {
            for (var message : messages) {
                FlatMessage flat;
                try {
                    flat = mapper.readValue(message.getBody(), FlatMessage.class);
                } catch (Exception deserializationFailure) {
                    // 反序列化失败：没有可用的 FlatMessage，无法记失败任务，保持挂起重投，绝不静默确认。
                    LoggerFactory.getLogger(PostCdcStreamConfig.class).warn("CDC 消息反序列化失败，挂起重投: {}",
                            message.getMsgId(), deserializationFailure);
                    return ConsumeOrderlyStatus.SUSPEND_CURRENT_QUEUE_A_MOMENT;
                }
                return switch (consumeService.consume(flat, message.getReconsumeTimes())) {
                    case SUCCESS -> ConsumeOrderlyStatus.SUCCESS;
                    case SUSPEND -> ConsumeOrderlyStatus.SUSPEND_CURRENT_QUEUE_A_MOMENT;
                };
            }
            return ConsumeOrderlyStatus.SUCCESS;
        });
        consumer.start();
        return consumer;
    }
}
