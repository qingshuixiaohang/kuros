package com.kuros.kurosbackend.search.cdc;

import com.kuros.kurosbackend.TestDatabases;
import com.kuros.kurosbackend.search.PostIndexService;
import com.kuros.kurosbackend.shared.exception.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

/**
 * CDC 失败任务记录与重放服务测试（Issue #208）。
 *
 * <p>seam：{@link PostCdcFailureService} 的公共方法——记录、列表、重放。用 H2（真实迁移 V20 建表）+
 * {@link MockitoSpyBean} 桩 {@link PostIndexService}（控制索引回源行为，不连 ES）做组件级验证：
 * 失败记录幂等、待重放列表、重放委派索引服务并按状态流转、重放失败不误报解决。
 *
 * <p>重放「按当前状态修正 / 查不到的文档被移除 / 幂等」的**真实索引链路**由
 * {@code PostIndexServiceIntegrationTest} 的重放用例覆盖（真实 ES），本类只覆盖重放的控制逻辑。
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
@Tag("cdc-failure")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PostCdcFailureServiceTest {

    private static final String POST_ID = "10000000-0000-0000-0000-000000000001";
    private static final String OTHER_POST_ID = "10000000-0000-0000-0000-000000000002";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> TestDatabases.h2Url("cdc-failure"));
    }

    @Autowired
    PostCdcFailureService failureService;

    @Autowired
    JdbcTemplate jdbc;

    @MockitoSpyBean
    PostIndexService postIndexService;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM post_cdc_failures");
        // 桩掉真实 ES 写入：本类只验重放的控制逻辑（委派 + 状态流转），索引链路由 ES 集成测试覆盖。
        org.mockito.Mockito.doNothing().when(postIndexService).index(anyString());
    }

    private FlatMessage message(String postId) {
        return new FlatMessage("kuros", "posts", "UPDATE", List.of(Map.of("id", postId)));
    }

    private String statusOf(String postId) {
        return jdbc.queryForObject("select status from post_cdc_failures where post_id = ?", String.class, postId);
    }

    /** 记录失败：按 postId 落一行 PAUSED，字段完整。 */
    @Test
    void 记录失败落一行暂停记录且字段完整() {
        failureService.recordFailure(message(POST_ID), "IllegalStateException", 3);

        assertThat(statusOf(POST_ID)).isEqualTo(PostCdcFailureService.STATUS_PAUSED);
        PostCdcFailureService.Failure failure = failureService.pendingFailures().stream()
                .filter(f -> f.postId().equals(POST_ID)).findFirst().orElseThrow();
        assertThat(failure.table()).isEqualTo("posts");
        assertThat(failure.type()).isEqualTo("UPDATE");
        assertThat(failure.errorType()).isEqualTo("IllegalStateException");
        assertThat(failure.reconsumeTimes()).isEqualTo(3);
        assertThat(failure.occurredAt()).isNotNull();
    }

    /** 同一 postId 重复失败只更新既有行，不产生重复——保证列表与重放幂等。 */
    @Test
    void 同一postId重复记录只更新不新增行() {
        failureService.recordFailure(message(POST_ID), "TimeoutException", 3);
        failureService.recordFailure(message(POST_ID), "ESUnavailableException", 5);

        Integer count = jdbc.queryForObject("select count(*) from post_cdc_failures where post_id = ?",
                Integer.class, POST_ID);
        assertThat(count).isEqualTo(1);
        assertThat(failureService.pendingFailures()).extracting("errorType")
                .containsExactly("ESUnavailableException");
        assertThat(failureService.pendingFailures()).extracting("reconsumeTimes")
                .containsExactly(5);
    }

    /** 一条消息多帖：每篇 postId 各记一行。 */
    @Test
    void 一条消息影响多帖时各记一行() {
        var batch = new FlatMessage("kuros", "post_tags", "INSERT",
                List.of(Map.of("post_id", POST_ID), Map.of("post_id", OTHER_POST_ID)));
        failureService.recordFailure(batch, "IllegalStateException", 3);

        assertThat(failureService.pendingFailures()).extracting("postId")
                .containsExactlyInAnyOrder(POST_ID, OTHER_POST_ID);
    }

    /** 重放成功：委派索引服务回源当前态，并把任务置为已解决。 */
    @Test
    void 重放成功委派索引服务并置为已解决() {
        failureService.recordFailure(message(POST_ID), "IllegalStateException", 3);

        failureService.replay(POST_ID);

        org.mockito.Mockito.verify(postIndexService).index(POST_ID);
        assertThat(statusOf(POST_ID)).isEqualTo(PostCdcFailureService.STATUS_RESOLVED);
        assertThat(failureService.pendingFailures()).extracting("postId").doesNotContain(POST_ID);
    }

    /** 重放不存在的失败任务：抛资源不存在，不触碰索引。 */
    @Test
    void 重放不存在的失败任务抛资源不存在() {
        assertThatThrownBy(() -> failureService.replay(POST_ID))
                .isInstanceOf(ResourceNotFoundException.class);
        org.mockito.Mockito.verify(postIndexService, org.mockito.Mockito.never()).index(anyString());
    }

    /** 重放本身失败：保持 PAUSED 不误报解决（更新时间以便再试）。 */
    @Test
    void 重放仍失败时保持暂停不误报解决() {
        failureService.recordFailure(message(POST_ID), "IllegalStateException", 3);
        doThrow(new IllegalStateException("ES 仍不可用")).when(postIndexService).index(POST_ID);

        assertThatThrownBy(() -> failureService.replay(POST_ID))
                .isInstanceOf(IllegalStateException.class);
        assertThat(statusOf(POST_ID)).as("重放失败不应置为已解决").isEqualTo(PostCdcFailureService.STATUS_PAUSED);
        assertThat(failureService.pendingFailures()).extracting("postId").contains(POST_ID);
    }

    /** 重放幂等：已解决的任务再次重放抛资源不存在（不再重复索引）。 */
    @Test
    void 已解决的任务再次重放抛资源不存在() {
        failureService.recordFailure(message(POST_ID), "IllegalStateException", 3);
        failureService.replay(POST_ID);

        assertThatThrownBy(() -> failureService.replay(POST_ID))
                .isInstanceOf(ResourceNotFoundException.class);
        org.mockito.Mockito.verify(postIndexService, org.mockito.Mockito.times(1)).index(POST_ID);
    }
}
