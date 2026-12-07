package com.kuros.kurosbackend.search.cdc;

import com.kuros.kurosbackend.TestDatabases;
import com.kuros.kurosbackend.search.PostIndexService;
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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * CDC 失败任务定时补偿扫描测试（Issue #208 follow-up）。
 *
 * <p>seam：{@link PostCdcFailureService#recoverPaused()}——定时扫描 PAUSED 失败任务并逐条重放的补偿逻辑。
 * 用 H2（真实迁移 V20 建表）+ {@link MockitoSpyBean} 桩 {@link PostIndexService}（控制索引回源行为，不连 ES）
 * 做组件级验证：拾取 PAUSED 行、重放成功置 RESOLVED、重放失败保持 PAUSED 且累计重试次数、
 * 已解决的行不重复处理、扫描异常不向外抛出。
 *
 * <p>重放的「按当前状态修正 / 幂等」真实索引链路由 {@code PostIndexServiceIntegrationTest} 覆盖（真实 ES），
 * 本类只覆盖补偿扫描的控制逻辑。
 *
 * <p>红→绿：先写此测试驱动 {@link PostCdcFailureService#recoverPaused()} 的实现。
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
@Tag("cdc-failure")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PostCdcFailureRecoveryTest {

    private static final String POST_ID = "10000000-0000-0000-0000-000000000001";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> TestDatabases.h2Url("cdc-failure-recovery"));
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
        // 桩掉真实 ES 写入：本类只验补偿扫描的控制逻辑（委派重放 + 状态流转 + 重试计数），索引链路由 ES 集成测试覆盖。
        doNothing().when(postIndexService).index(anyString());
    }

    private FlatMessage message(String postId) {
        return new FlatMessage("kuros", "posts", "UPDATE", List.of(Map.of("id", postId)));
    }

    private String statusOf(String postId) {
        return jdbc.queryForObject("select status from post_cdc_failures where post_id = ?", String.class, postId);
    }

    private int reconsumeTimesOf(String postId) {
        return jdbc.queryForObject("select reconsume_times from post_cdc_failures where post_id = ?",
                Integer.class, postId);
    }

    /** 定时扫描拾取 PAUSED 行，重放成功后置为已解决。 */
    @Test
    void 定时扫描拾取暂停任务重放成功后置为已解决() {
        failureService.recordFailure(message(POST_ID), "IllegalStateException", 3);

        int resolved = failureService.recoverPaused();

        assertThat(resolved).isEqualTo(1);
        assertThat(statusOf(POST_ID)).isEqualTo(PostCdcFailureService.STATUS_RESOLVED);
        assertThat(failureService.pendingFailures()).extracting("postId").doesNotContain(POST_ID);
        verify(postIndexService).index(POST_ID);
    }

    /** 重放仍失败：保持 PAUSED，累计重试次数，不误报解决。 */
    @Test
    void 重放仍失败保持暂停且重试次数递增() {
        failureService.recordFailure(message(POST_ID), "IllegalStateException", 3);
        doThrow(new IllegalStateException("ES 仍不可用")).when(postIndexService).index(POST_ID);

        int resolved = failureService.recoverPaused();

        assertThat(resolved).as("重放失败不应计入已解决").isZero();
        assertThat(statusOf(POST_ID)).as("重放失败不应置为已解决").isEqualTo(PostCdcFailureService.STATUS_PAUSED);
        assertThat(reconsumeTimesOf(POST_ID)).as("重放失败应累计重试次数").isEqualTo(4);
        assertThat(failureService.pendingFailures()).extracting("postId").contains(POST_ID);
    }

    /** 幂等：已解决的任务不再被扫描重复处理（不重复打索引）。 */
    @Test
    void 已解决的任务不被定时扫描重复处理() {
        failureService.recordFailure(message(POST_ID), "IllegalStateException", 3);
        failureService.recoverPaused();

        failureService.recoverPaused();

        verify(postIndexService, times(1)).index(POST_ID);
    }

    /** 扫描异常不向外抛出：单行重放失败被内部消化，不影响调用方与其他定时任务。 */
    @Test
    void 扫描异常不向外抛出() {
        failureService.recordFailure(message(POST_ID), "IllegalStateException", 3);
        doThrow(new IllegalStateException("ES 仍不可用")).when(postIndexService).index(POST_ID);

        assertThatCode(() -> failureService.recoverPaused()).doesNotThrowAnyException();
    }
}
