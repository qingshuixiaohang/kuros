package com.kuros.kurosbackend.interaction;

import com.kuros.kurosbackend.interaction.service.*;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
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
        when(inbox.findPendingDueAfterId(anyLong(), anyInt())).thenReturn(java.util.List.of(e1, e2, e3, other));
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

    private InteractionEventInbox.WindowEvent item(long id, String op, String post) {
        return new InteractionEventInbox.WindowEvent(id, new com.kuros.kurosbackend.interaction.event.InteractionEvent(
                op, post, "user-" + op, com.kuros.kurosbackend.interaction.event.InteractionType.LIKE, id));
    }

    @Test
    void 注册所需指标且drain结果检查未解决事件() {
        var inbox = mock(InteractionEventInbox.class);
        var lock = mock(DistributedLock.class);
        var meters = new SimpleMeterRegistry();
        when(inbox.snapshotMaxId()).thenReturn(0L);
        when(inbox.findPendingDueAfterId(anyLong(), anyInt())).thenReturn(java.util.List.of());
        doAnswer(invocation -> invocation.<java.util.function.Function<java.util.function.BooleanSupplier, Boolean>>getArgument(2).apply(() -> true))
                .when(lock).withLockWhileOwned(anyString(), anyInt(), any());
        var aggregator = new InteractionWindowAggregator(inbox, mock(InteractionProjectionService.class), lock, 10, 30, 3, "drain", meters);
        when(inbox.pendingCountForPost("post")).thenReturn(1L, 0L);
        assertThat(aggregator.flushPost("post")).isFalse();
        assertThat(aggregator.flushPost("post")).isTrue();
        assertThat(meters.find("interaction.window.pending.count").gauge()).isNotNull();
        assertThat(meters.find("interaction.window.oldest.pending.age.ms").gauge()).isNotNull();
        assertThat(meters.find("interaction.window.paused.count").gauge()).isNotNull();
        assertThat(meters.find("interaction.window.flush.duration").timer()).isNotNull();
        for (String name : java.util.List.of("interaction.window.groups.applied", "interaction.window.events.applied", "interaction.window.groups.failed"))
            assertThat(meters.find(name).counter()).isNotNull();
    }
}
