package com.kuros.kurosbackend.cache;

import com.kuros.kurosbackend.TestDatabases;
import com.kuros.kurosbackend.comment.api.CreateCommentRequest;
import com.kuros.kurosbackend.comment.service.CommunityCommentService;
import com.kuros.kurosbackend.post.api.CreatePostRequest;
import com.kuros.kurosbackend.post.api.PostDetailResponse;
import com.kuros.kurosbackend.post.service.CommunityPostService;
import com.kuros.kurosbackend.post.service.PostPublishingService;
import com.kuros.kurosbackend.shared.cache.CacheNames;
import com.kuros.kurosbackend.shared.exception.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 帖子详情版本栅栏的写路径集成测试（Issue #205 / #202 规格）。
 *
 * 组件级测试已用可控 loader 验证「旧回源 → 提交后失效 → 恢复回填」的确定性交错；
 * 本测试在服务层用真实事务 + 真实 Redis 验证写路径是否正确接入版本化失效：
 * 发布/编辑/删除/评论变更经 {@code CacheInvalidationAfterCommit} 在提交后对 {@link CacheNames#POST_DETAIL}
 * 走「版本 INCR + 内容 DEL」的原子失效，使旧内容（含旧空值语义）不残留、新内容可正常回填。
 */
@Tag("integration")
@SpringBootTest(properties = "spring.cache.type=caffeine")
@ActiveProfiles("test")
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PostDetailVersionFenceWritePathIntegrationTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static final String AUTHOR = "10000000-0000-0000-0000-000000000001";
    private static final String COMMENTER = "10000000-0000-0000-0000-000000000002";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.datasource.url", () -> TestDatabases.h2Url("post-detail-fence"));
    }

    @Autowired PostPublishingService publishing;
    @Autowired CommunityPostService details;
    @Autowired CommunityCommentService comments;
    @Autowired CacheManager caches;
    @Autowired StringRedisTemplate redisTemplate;

    @BeforeEach
    void setUp() {
        Objects.requireNonNull(redisTemplate.getConnectionFactory()).getConnection().serverCommands().flushDb();
        Objects.requireNonNull(caches.getCache(CacheNames.POST_DETAIL)).clear();
    }

    private String contentKey(String id) {
        return "cache:postDetail:" + id;
    }

    private String versionKey(String id) {
        return contentKey(id) + ":version";
    }

    @Test
    void 发布后建立版本基线且可正常回填() {
        String id = publish("发布建立基线帖");

        // 发布提交后建立版本基线（失效一次 INCR 版本）
        assertThat(redisTemplate.opsForValue().get(versionKey(id))).isNotNull();

        // 首次读：版本匹配，正常回填 L1 + L2
        PostDetailResponse detail = details.findPublishedById(id);
        assertThat(detail.title()).isEqualTo("发布建立基线帖");
        assertThat(redisTemplate.opsForValue().get(contentKey(id))).contains("发布建立基线帖");
    }

    @Test
    void 编辑提交后版本前进旧内容不残留新内容可回填() {
        String id = publish("编辑前标题");
        // 预热：旧内容进入 L1 + L2，版本基线存在
        details.findPublishedById(id);
        String versionBefore = redisTemplate.opsForValue().get(versionKey(id));

        // 编辑（事务提交后失效：版本前进 + 内容删除）
        publishing.update(id, AUTHOR, new CreatePostRequest(
                "GENERAL", "攻略", "编辑后标题", "新摘要", "新正文", List.of(), List.of()));

        // 提交后失效：版本前进、旧内容键被删除（旧值不残留）
        assertThat(redisTemplate.opsForValue().get(versionKey(id))).isNotEqualTo(versionBefore);
        assertThat(redisTemplate.hasKey(contentKey(id))).isFalse();

        // 新内容可正常回填
        PostDetailResponse detail = details.findPublishedById(id);
        assertThat(detail.title()).isEqualTo("编辑后标题");
        assertThat(redisTemplate.opsForValue().get(contentKey(id))).contains("编辑后标题");
    }

    @Test
    void 删除提交后版本前进且读不到旧内容() {
        String id = publish("删除测试帖");
        details.findPublishedById(id); // 预热
        String versionBefore = redisTemplate.opsForValue().get(versionKey(id));

        publishing.delete(id, AUTHOR);

        // 提交后失效：版本前进、内容键删除
        assertThat(redisTemplate.opsForValue().get(versionKey(id))).isNotEqualTo(versionBefore);
        assertThat(redisTemplate.hasKey(contentKey(id))).isFalse();

        // 删除后读不到：旧内容不得回填（读会写 __NULL__ 哨兵防穿透，但绝不会装回已删的旧内容）
        assertThatThrownBy(() -> details.findPublishedById(id))
                .isInstanceOf(ResourceNotFoundException.class);
        String afterDelete = redisTemplate.opsForValue().get(contentKey(id));
        assertThat(afterDelete).as("删除后不得回填旧内容").doesNotContain("删除测试帖");
    }

    @Test
    void 评论变更后版本前进旧内容不残留() {
        String id = publish("评论变更测试帖");
        details.findPublishedById(id); // 预热
        String versionBefore = redisTemplate.opsForValue().get(versionKey(id));

        // 评论新增（commentCount 是缓存内容字段）→ 提交后失效版本化
        comments.create(id, COMMENTER, new CreateCommentRequest("一条评论", null));

        // 提交后失效：版本前进、旧内容键被删除（旧 commentCount 不残留）
        assertThat(redisTemplate.opsForValue().get(versionKey(id))).isNotEqualTo(versionBefore);
        assertThat(redisTemplate.hasKey(contentKey(id))).isFalse();

        // 重新读：新内容（含更新的 commentCount）正常回填
        PostDetailResponse detail = details.findPublishedById(id);
        assertThat(detail.title()).isEqualTo("评论变更测试帖");
        assertThat(detail.commentCount()).isEqualTo(1L);
    }

    private String publish(String title) {
        return publishing.publish(new CreatePostRequest(
                "GUIDE", "攻略", title, "测试摘要", "测试正文内容", List.of(), List.of()), AUTHOR).id();
    }
}
