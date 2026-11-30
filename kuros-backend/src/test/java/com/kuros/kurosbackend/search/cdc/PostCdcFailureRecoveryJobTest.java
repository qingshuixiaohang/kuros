package com.kuros.kurosbackend.search.cdc;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.verify;

/**
 * CDC 失败任务定时补偿扫描调度入口测试（Issue #208 follow-up）。
 *
 * <p>seam：{@link PostCdcFailureRecoveryJob#recoverPausedFailures()}——纯单测，验证它只做调度编排：
 * 委派 {@link PostCdcFailureService#recoverPaused()}，且服务抛异常时被消化、不向外抛出
 * （保证调度线程不被 DB/ES 故障打挂）。补偿的具体逻辑由
 * {@code PostCdcFailureRecoveryTest}（组件级 H2）覆盖。
 *
 * <p>红→绿：先写此测试驱动 {@link PostCdcFailureRecoveryJob} 的实现。
 */
@ExtendWith(MockitoExtension.class)
class PostCdcFailureRecoveryJobTest {

    @Mock
    PostCdcFailureService failureService;

    PostCdcFailureRecoveryJob job;

    @BeforeEach
    void setUp() {
        job = new PostCdcFailureRecoveryJob(failureService);
    }

    /** 调度入口委派失败服务执行补偿扫描。 */
    @Test
    void 调度入口委派失败服务执行补偿扫描() {
        job.recoverPausedFailures();

        verify(failureService).recoverPaused();
    }

    /** 服务抛异常时被消化：调度入口不向外抛出，避免打挂调度线程、影响其他定时任务。 */
    @Test
    void 服务抛异常时调度入口不向外抛出() {
        org.mockito.Mockito.doThrow(new IllegalStateException("DB 不可用"))
                .when(failureService).recoverPaused();

        assertThatCode(() -> job.recoverPausedFailures()).doesNotThrowAnyException();
    }
}
