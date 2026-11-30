package com.kuros.kurosbackend.user.client;

import com.kuros.kurosbackend.shared.api.ApiResponse;
import com.kuros.kurosbackend.shared.exception.ServiceUnavailableException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class FollowingIdsTest {
    @Test
    void 逐批读取关注编号且上游异常不返回不完整结果() {
        UserDirectoryClient client = mock(UserDirectoryClient.class);
        UserDirectoryFacade facade = new UserDirectoryFacade(client);
        when(client.followingIds("reader", null)).thenReturn(new ApiResponse<>(
                new UserDirectoryClient.FollowingIds(List.of("a", "b"), "b"), null));
        when(client.followingIds("reader", "b")).thenReturn(new ApiResponse<>(
                new UserDirectoryClient.FollowingIds(List.of("c"), null), null));
        assertThat(facade.followingIds("reader")).containsExactlyInAnyOrder("a", "b", "c");
        when(client.followingIds("reader", "b")).thenThrow(new IllegalStateException("unavailable"));
        assertThatThrownBy(() -> facade.followingIds("reader")).isInstanceOf(ServiceUnavailableException.class);
    }

    @Test
    void 逐批读取粉丝编号且失败时不返回部分粉丝() {
        UserDirectoryClient client = mock(UserDirectoryClient.class);
        UserDirectoryFacade facade = new UserDirectoryFacade(client);
        when(client.followerIds("author", null)).thenReturn(new ApiResponse<>(
                new UserDirectoryClient.FollowingIds(List.of("a", "b"), "b"), null));
        when(client.followerIds("author", "b")).thenReturn(new ApiResponse<>(
                new UserDirectoryClient.FollowingIds(List.of("c"), null), null));
        assertThat(facade.followerIds("author")).containsExactlyInAnyOrder("a", "b", "c");
        when(client.followerIds("author", "b")).thenThrow(new IllegalStateException("unavailable"));
        assertThatThrownBy(() -> facade.followerIds("author")).isInstanceOf(ServiceUnavailableException.class);
    }

    @Test
    void 不接受无法推进的游标() {
        UserDirectoryClient client = mock(UserDirectoryClient.class);
        when(client.followingIds("reader", null)).thenReturn(new ApiResponse<>(
                new UserDirectoryClient.FollowingIds(List.of("a"), "a"), null));
        when(client.followingIds("reader", "a")).thenReturn(new ApiResponse<>(
                new UserDirectoryClient.FollowingIds(List.of("a"), "a"), null));
        assertThatThrownBy(() -> new UserDirectoryFacade(client).followingIds("reader"))
                .isInstanceOf(ServiceUnavailableException.class);
    }
}
