package com.kuros.kurosbackend.search.cdc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * CDC 索引失败任务定时补偿扫描（Issue #208 follow-up）。
 *
 * <p>对 {@code post_cdc_failures} 中处于 {@code PAUSED} 的失败任务周期性重放，按当前数据库状态修正搜索索引，
 * 使瞬时故障（ES 短时不可用等）在无人介入时也能自动追平，而非只依赖管理员手动触发 {@code /replay}。
 * 参考互动侧 {@code InteractionProjectionService#recoverPending} 的定时补偿模式。
 *
 * <p>本类只承担 {@code @Scheduled} 调度入口，补偿逻辑收敛在 {@link PostCdcFailureService#recoverPaused}——
 * 该方法内部已消化单行重放与扫描异常（只记日志不抛出），故调度线程不会被 DB/ES 故障打挂、不影响其他定时任务；
 * 未处理的行留待下轮再试。
 *
 * <p>周期与批量由 {@code app.search.cdc.failure-recovery.*} 配置：默认 30s（对齐互动侧补偿节奏），
 * 单轮上限 100 行，避免每轮无意义重复打爆 ES。
 */
@Component
public class PostCdcFailureRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(PostCdcFailureRecoveryJob.class);

    private final PostCdcFailureService failureService;

    public PostCdcFailureRecoveryJob(PostCdcFailureService failureService) {
        this.failureService = failureService;
    }

    @Scheduled(fixedDelayString = "${app.search.cdc.failure-recovery.fixed-delay-ms:30000}")
    public void recoverPausedFailures() {
        try {
            failureService.recoverPaused();
        } catch (RuntimeException exception) {
            // 双保险：recoverPaused 已内部消化异常，这里再兜一层，确保任何意外都不会冒泡到调度线程。
            log.error("CDC 失败任务定时补偿扫描异常", exception);
        }
    }
}
