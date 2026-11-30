package com.kuros.kurosbackend.feed.event;

import com.kuros.kurosbackend.feed.redis.FeedTimelineStore;
import com.kuros.kurosbackend.user.client.UserDirectoryFacade;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FeedFanoutListenerTest {
    @Test
    void 发帖时全部粉丝收到时间线推送() {
        var users = mock(UserDirectoryFacade.class);
        var timeline = mock(FeedTimelineStore.class);
        var followers = IntStream.range(0, 5300).mapToObj(i -> "f" + i).collect(Collectors.toSet());
        when(users.followerIds("author")).thenReturn(followers);
        var time = LocalDateTime.of(2026, 1, 1, 12, 0);
        new FeedFanoutListener(users, timeline).onPostPublished(new PostPublishedEvent("post", "author", time));
        verify(timeline).pushToTimelines(eq("post"), eq("author"), eq(time),
                argThat(ids -> ids.size() == followers.size() && ids.containsAll(followers)));
    }

    @Test
    void 无粉丝不写时间线() {
        var users = mock(UserDirectoryFacade.class);
        var timeline = mock(FeedTimelineStore.class);
        when(users.followerIds("author")).thenReturn(Set.of());
        new FeedFanoutListener(users, timeline).onPostPublished(new PostPublishedEvent("post", "author", LocalDateTime.now()));
        verifyNoInteractions(timeline);
    }

    @Test
    void 用户服务或时间线失败时不向发帖调用方抛出异常() {
        var users = mock(UserDirectoryFacade.class);
        var timeline = mock(FeedTimelineStore.class);
        var listener = new FeedFanoutListener(users, timeline);
        var event = new PostPublishedEvent("post", "author", LocalDateTime.now());
        when(users.followerIds("author")).thenThrow(new IllegalStateException("user unavailable"));
        assertThatCode(() -> listener.onPostPublished(event)).doesNotThrowAnyException();
        verifyNoInteractions(timeline);
        doReturn(Set.of("fan")).when(users).followerIds("author");
        doThrow(new IllegalStateException("redis unavailable")).when(timeline)
                .pushToTimelines(anyString(), anyString(), any(), anyList());
        assertThatCode(() -> listener.onPostPublished(event)).doesNotThrowAnyException();
    }
}
