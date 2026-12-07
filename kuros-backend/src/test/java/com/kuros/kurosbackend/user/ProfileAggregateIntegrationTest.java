package com.kuros.kurosbackend.user;

import com.kuros.kurosbackend.TestDatabases;
import com.kuros.kurosbackend.shared.api.PageMeta;
import com.kuros.kurosbackend.shared.api.PageResult;
import com.kuros.kurosbackend.user.client.UserBriefDto;
import com.kuros.kurosbackend.user.client.UserDirectoryFacade;
import com.kuros.kurosbackend.user.service.ProfileService;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class ProfileAggregateIntegrationTest {
    @Container static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.datasource.url", () -> TestDatabases.h2Url("profile-aggregate"));
    }
    @Autowired ProfileService profile;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @MockitoBean UserDirectoryFacade users;

    @Test
    void 聚合保留已发布帖子统计和无帖用户的零值() {
        String reader = "profile-test-user";
        String author = "10000000-0000-0000-0000-000000000002";
        when(users.requireUser(reader)).thenReturn(new UserBriefDto(reader, "reader", null, null));
        var entries = List.of(new UserBriefDto(author, "作者", null, null),
                new UserBriefDto("no-posts", "无帖", null, null));
        var page = new PageResult<>(entries, new PageMeta(1, 2, 2, 1));
        when(users.following(eq(reader), anyInt(), anyInt())).thenReturn(page);
        when(users.followers(eq(reader), anyInt(), anyInt())).thenReturn(page);
        var result = profile.findOwn(reader, 1, 2);
        assertThat(result.following().items().getFirst().postCount()).isEqualTo(1);
        assertThat(result.following().items().getFirst().likeCount()).isEqualTo(5100);
        assertThat(result.following().items().getLast().postCount()).isZero();
        assertThat(result.fans().items().getFirst().likeCount()).isEqualTo(5100);
        jdbc.update("update posts set status = 'DELETED' where author_id = ? and status = 'PUBLISHED'", author);
        try {
            var afterDeletion = profile.findOwn(reader, 1, 2);
            assertThat(afterDeletion.following().items().getFirst().postCount()).isZero();
            assertThat(afterDeletion.following().items().getFirst().likeCount()).isZero();
        } finally {
            jdbc.update("update posts set status = 'PUBLISHED' where author_id = ? and status = 'DELETED'", author);
        }
    }

    @Test
    void 关注和粉丝列表扩大时统计查询不应逐用户增长() {
        String reader = "profile-test-user";
        when(users.requireUser(reader)).thenReturn(new UserBriefDto(reader, "reader", null, null));
        var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            long[] counts = new long[3];
            int[] sizes = {1, 20, 50};
            for (int i = 0; i < sizes.length; i++) {
                int size = sizes[i];
                List<UserBriefDto> entries = IntStream.range(0, size)
                        .mapToObj(n -> new UserBriefDto("profile-author-" + n, "author", null, null)).toList();
                var page = new PageResult<>(entries, new PageMeta(1, size, size, 1));
                when(users.following(eq(reader), anyInt(), anyInt())).thenReturn(page);
                when(users.followers(eq(reader), anyInt(), anyInt())).thenReturn(page);
                stats.clear();
                var result = profile.findOwn(reader, 1, 50);
                counts[i] = stats.getPrepareStatementCount();
                assertThat(result.following().items()).hasSize(size);
                assertThat(result.fans().items()).hasSize(size);
                System.out.printf("PROFILE_SQL size=%d statements=%d%n", size, counts[i]);
            }
            assertThat(counts[2]).as("50 人的 SQL 数应接近 1 人").isLessThanOrEqualTo(counts[0] + 4);
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }
}
