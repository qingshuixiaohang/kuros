package com.kuros.kurosbackend.interaction;

import com.kuros.kurosbackend.interaction.service.*;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InteractionWindowAggregatorUnitTest {
    @Test
    void 整组失败后按前缀逐事件回退并暂停毒事件而继续其他帖子() {
        var inbox = mock(InteractionEventInbox.class);
        var projection = mock(InteractionProjectionService.class);
        var lock = mock(DistributedLock.class);
        var meters = new SimpleMeterRegistry();
        var e1 = item(1, "a", "p1"); var e2 = item(2, "b", "p1"); var e3 = item(3, "c", "p1"); var other = item(4, "d", "p2");
        when(inbox.snapshotMaxId()).thenReturn(4L);
        when(inbox.findActiveShards(4L)).thenReturn(java.util.List.of(0));
        when(inbox.findPendingDueForShard(eq(0), eq(4L), anyInt())).thenReturn(java.util.List.of(e1, e2, e3, other));
        when(projection.isPostBlocked(anyString())).thenReturn(false);
        when(inbox.attempts(2)).thenReturn(2);
        doAnswer(invocation -> invocation.<java.util.function.Function<java.util.function.BooleanSupplier, Boolean>>getArgument(2).apply(() -> true))
                .when(lock).withLockWhileOwned(anyString(), anyInt(), any());
        doAnswer(call -> {
            var events = call.<java.util.List<InteractionEventInbox.WindowEvent>>getArgument(1);
            if (events.size() > 1 || events.getFirst().event().eventId().equals("b")) throw new IllegalStateException("injected");
            return null;
        }).when(projection).applyWindow(anyString(), anyList());
        var aggregator = new InteractionWindowAggregator(inbox, projection, lock, 10, 30, 3, "window", meters);
        aggregator.flush();
        verify(projection).applyWindow("p1", java.util.List.of(e1));
        verify(projection).applyWindow("p1", java.util.List.of(e2));
        verify(projection, never()).applyWindow("p1", java.util.List.of(e3));
        verify(inbox).recordAttempt(eq(2L), anyLong());
        verify(projection).pauseEvent(e2.event(), 2L, IllegalStateException.class.getName());
        verify(inbox, never()).markPaused(anyLong());
        verify(projection).applyWindow("p2", java.util.List.of(other));
    }

    @Test
    void 无快照或无活跃分片时不获取锁也不提交任务() {
        var inbox = mock(InteractionEventInbox.class);
        var lock = mock(DistributedLock.class);
        var executor = mock(java.util.concurrent.Executor.class);
        var aggregator = new InteractionWindowAggregator(inbox, mock(InteractionProjectionService.class), lock, executor,
                10, 30, 3, "window", new SimpleMeterRegistry());
        when(inbox.snapshotMaxId()).thenReturn(0L, 10L);
        when(inbox.findActiveShards(10L)).thenReturn(java.util.List.of());

        aggregator.flush();
        aggregator.flush();

        verify(lock, never()).withLockWhileOwned(anyString(), anyInt(), any());
        verify(executor, never()).execute(any());
    }

    @Test
    void 活跃分片在专用线程池并行且使用各自锁() throws Exception {
        var inbox = mock(InteractionEventInbox.class);
        var projection = mock(InteractionProjectionService.class);
        var lock = mock(DistributedLock.class);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var bothStarted = new java.util.concurrent.CountDownLatch(2);
        try {
            var e1 = item(1, "a", "p1");
            var e2 = item(2, "b", "p2");
            when(inbox.snapshotMaxId()).thenReturn(2L);
            when(inbox.findActiveShards(2L)).thenReturn(java.util.List.of(1, 3));
            when(inbox.findPendingDueForShard(eq(1), eq(2L), anyInt())).thenReturn(java.util.List.of(e1), java.util.List.of());
            when(inbox.findPendingDueForShard(eq(3), eq(2L), anyInt())).thenReturn(java.util.List.of(e2), java.util.List.of());
            when(projection.isPostBlocked(anyString())).thenReturn(false);
            doAnswer(invocation -> invocation.<java.util.function.Function<java.util.function.BooleanSupplier, Boolean>>getArgument(2).apply(() -> true))
                    .when(lock).withLockWhileOwned(anyString(), anyInt(), any());
            doAnswer(invocation -> {
                bothStarted.countDown();
                if (!bothStarted.await(3, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("分片未并行启动");
                return null;
            }).when(projection).applyWindow(anyString(), anyList());

            var aggregator = new InteractionWindowAggregator(inbox, projection, lock, executor, 10, 30, 3, "window", new SimpleMeterRegistry());
            aggregator.flush();

            verify(lock).withLockWhileOwned(eq("lock:interaction-window-aggregator:shard:1"), eq(30), any());
            verify(lock).withLockWhileOwned(eq("lock:interaction-window-aggregator:shard:3"), eq(30), any());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void 单分片意外失败不阻止同轮其他分片完成() {
        var inbox = mock(InteractionEventInbox.class);
        var projection = mock(InteractionProjectionService.class);
        var lock = mock(DistributedLock.class);
        when(inbox.snapshotMaxId()).thenReturn(2L);
        when(inbox.findActiveShards(2L)).thenReturn(java.util.List.of(1, 2));
        when(inbox.findPendingDueForShard(eq(1), eq(2L), anyInt())).thenThrow(new IllegalStateException("broken shard"));
        var healthy = item(2, "healthy", "healthy-post");
        when(inbox.findPendingDueForShard(eq(2), eq(2L), anyInt())).thenReturn(java.util.List.of(healthy), java.util.List.of());
        when(projection.isPostBlocked(anyString())).thenReturn(false);
        doAnswer(invocation -> invocation.<java.util.function.Function<java.util.function.BooleanSupplier, Boolean>>getArgument(2).apply(() -> true))
                .when(lock).withLockWhileOwned(anyString(), anyInt(), any());

        var aggregator = new InteractionWindowAggregator(inbox, projection, lock, Runnable::run, 10, 30, 3, "window", new SimpleMeterRegistry());
        aggregator.flush();

        verify(projection).applyWindow("healthy-post", java.util.List.of(healthy));
    }

    @Test
    void 线程池关闭后的拒绝不会卡住调度线程() {
        var inbox = mock(InteractionEventInbox.class);
        var lock = mock(DistributedLock.class);
        var executor = com.kuros.kurosbackend.interaction.event.InteractionStreamConfig.interactionWindowExecutor(1, 2);
        executor.shutdown();
        when(inbox.snapshotMaxId()).thenReturn(1L);
        when(inbox.findActiveShards(1L)).thenReturn(java.util.List.of(1));
        var aggregator = new InteractionWindowAggregator(inbox, mock(InteractionProjectionService.class), lock, executor,
                10, 30, 3, "window", new SimpleMeterRegistry());

        assertThatCode(aggregator::flush).doesNotThrowAnyException();
        verifyNoInteractions(lock);
    }

    private InteractionEventInbox.WindowEvent item(long id, String op, String post) {
        return new InteractionEventInbox.WindowEvent(id, new com.kuros.kurosbackend.interaction.event.InteractionEvent(
                op, post, "user-" + op, com.kuros.kurosbackend.interaction.event.InteractionType.LIKE, id));
    }

    @Test
    void 注册所需指标且drain结果检查未解决事件() {
        var inbox = mock(InteractionEventInbox.class);
        var lock = mock(DistributedLock.class);
        var meters = new SimpleMeterRegistry();
        when(inbox.shardOf("post")).thenReturn(7);
        doAnswer(invocation -> invocation.<java.util.function.Function<java.util.function.BooleanSupplier, Boolean>>getArgument(2).apply(() -> true))
                .when(lock).withLockWhileOwned(anyString(), anyInt(), any());
        var aggregator = new InteractionWindowAggregator(inbox, mock(InteractionProjectionService.class), lock, 10, 30, 3, "drain", meters);
        when(inbox.pendingCountForPost("post")).thenReturn(1L, 0L);
        assertThat(aggregator.flushPost("post")).isFalse();
        assertThat(aggregator.flushPost("post")).isTrue();
        verify(lock, times(2)).withLockWhileOwned(eq("lock:interaction-window-aggregator:shard:7"), eq(30), any());
        verifyNoMoreInteractions(lock);
        assertThat(meters.find("interaction.window.pending.count").gauge()).isNotNull();
        assertThat(meters.find("interaction.window.oldest.pending.age.ms").gauge()).isNotNull();
        assertThat(meters.find("interaction.window.paused.count").gauge()).isNotNull();
        assertThat(meters.find("interaction.window.flush.duration").timer()).isNotNull();
        for (String name : java.util.List.of("interaction.window.groups.applied", "interaction.window.events.applied", "interaction.window.groups.failed"))
            assertThat(meters.find(name).counter()).isNotNull();
    }
}
