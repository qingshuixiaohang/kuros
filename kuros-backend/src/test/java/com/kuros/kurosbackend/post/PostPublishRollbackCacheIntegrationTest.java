package com.kuros.kurosbackend.post;

import com.kuros.kurosbackend.TestDatabases;
import com.kuros.kurosbackend.post.api.CreatePostRequest;
import com.kuros.kurosbackend.post.api.PostDetailResponse;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import com.kuros.kurosbackend.post.service.CommunityPostService;
import com.kuros.kurosbackend.post.service.PostPublishingService;
import com.kuros.kurosbackend.shared.cache.CacheNames;
import com.kuros.kurosbackend.shared.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

@Tag("integration")
@SpringBootTest(properties = "spring.cache.type=caffeine")
@ActiveProfiles("test")
@Testcontainers
class PostPublishRollbackCacheIntegrationTest {
    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.datasource.url", () -> TestDatabases.h2Url("post-publish-rollback"));
    }

    @Autowired PostPublishingService publishing;
    @Autowired CommunityPostService details;
    @Autowired CommunityPostRepository posts;
    @Autowired PlatformTransactionManager transactions;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired CacheManager caches;

    @Test
    void rolledBackPublishMustNotLeaveVisibleDetailInEitherCache() {
        AtomicReference<PostDetailResponse> published = new AtomicReference<>();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            published.set(publishing.publish(new CreatePostRequest(
                    "GENERAL", "category", "rollback title", "rollback excerpt", "rollback body",
                    List.of(), List.of()), "rollback-author"));
            status.setRollbackOnly();
        });

        String id = published.get().id();
        String key = "cache:" + CacheNames.POST_DETAIL + ":" + id;
        assertThat(posts.findById(id)).as("the database transaction rolled back").isEmpty();
        Object localValue = caches.getCache(CacheNames.POST_DETAIL).get(id);
        String redisValue = redisTemplate.opsForValue().get(key);
        caches.getCache(CacheNames.POST_DETAIL).evict(id);
        AtomicReference<PostDetailResponse> leaked = new AtomicReference<>();
        try {
            leaked.set(details.findPublishedById(id));
        } catch (ResourceNotFoundException expected) {
            // Missing is the expected result after rollback.
        }
        assertAll(
                () -> assertThat(localValue).as("L1 after rollback").isNull(),
                () -> assertThat(redisValue).as("Redis after rollback").isNull(),
                () -> assertThat(leaked.get()).as("detail read after clearing L1").isNull());
    }
}
