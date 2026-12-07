package com.kuros.kurosbackend.interaction;

import com.kuros.kurosbackend.interaction.event.InteractionStreamConfig;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import static org.assertj.core.api.Assertions.assertThat;

class InteractionStreamConfigUnitTest {
    @Test
    void executorBean方法静态且线程池参数适合分片工作() throws Exception {
        var beanMethod = InteractionStreamConfig.class.getMethod("interactionWindowExecutor", int.class, int.class);
        assertThat(Modifier.isStatic(beanMethod.getModifiers())).isTrue();

        ThreadPoolTaskExecutor executor = InteractionStreamConfig.interactionWindowExecutor(2, 8);
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(2);
            assertThat(executor.getMaxPoolSize()).isEqualTo(2);
            assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isGreaterThanOrEqualTo(8);
            assertThat(executor.getThreadNamePrefix()).isEqualTo("interaction-window-worker-");
            assertThat(fieldValue(executor, "waitForTasksToCompleteOnShutdown")).isEqualTo(true);
            assertThat(fieldValue(executor, "awaitTerminationMillis")).isEqualTo(30_000L);
        } finally {
            executor.shutdown();
        }
    }

    private Object fieldValue(Object instance, String fieldName) throws Exception {
        Class<?> type = instance.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(instance);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName);
    }
}
