package com.kuros.kurosbackend.search.cdc;

import com.kuros.kurosbackend.search.PostIndexService;
import com.kuros.kurosbackend.shared.exception.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * CDC 索引失败任务记录与重放服务（Issue #208）。
 *
 * <p>参考互动侧 {@code InteractionProjectionService} 的 {@code interaction_failures} 模式：
 * 索引处理重试超限后把失败落库（状态 {@code PAUSED}），管理员可查待重放列表并按 postId 重放。
 *
 * <p>**按 postId 记录而非按消息记录**：一条 CDC 消息可能影响多篇帖子（如批量改标签），
 * 而重放的最小单位是「一篇帖子的当前状态」（{@link PostIndexService#index}
 * 回源读 DB 当前态、查不到则删文档），故每篇受影响的 postId 记一行，重放时逐篇重放。同一 postId 重复失败
 * 只更新既有 {@code PAUSED} 行（更新错误类型与时间），不产生重复行——保证重放幂等、列表不膨胀。
 *
 * <p>postId 的判定复用 {@link PostCdcHandler#affectedPostIds}（处理与记录共用同一契约，避免漂移）。
 * 消息体本身不入库：重放按 postId 回源当前态即可，无需保留原始 binlog 内容（已确认决策）。
 */
@Service
public class PostCdcFailureService {

    private static final Logger log = LoggerFactory.getLogger(PostCdcFailureService.class);

    /** 失败任务状态：待重放（管理员可触发）。 */
    public static final String STATUS_PAUSED = "PAUSED";
    /** 失败任务状态：已重放解决。 */
    public static final String STATUS_RESOLVED = "RESOLVED";

    private final JdbcTemplate jdbc;
    private final PostCdcHandler handler;
    private final PostIndexService postIndexService;
    private final int recoveryBatchSize;

    public PostCdcFailureService(JdbcTemplate jdbc, PostCdcHandler handler, PostIndexService postIndexService,
                                 @Value("${app.search.cdc.failure-recovery.batch-size:100}") int recoveryBatchSize) {
        this.jdbc = jdbc;
        this.handler = handler;
        this.postIndexService = postIndexService;
        this.recoveryBatchSize = recoveryBatchSize;
    }

    /** 一条失败任务的视图，用于列表展示。 */
    public record Failure(String postId, String table, String type, String errorType, int reconsumeTimes,
                          String status, LocalDateTime occurredAt) { }

    /**
     * 记录一条变更的失败任务：对消息影响的每个 postId 落一行 {@code PAUSED}。
     *
     * <p>幂等：已存在同一 postId 的行则更新（含把已解决的任务重新打开为暂停——重放后又失败需再次待重放），
     * 否则插入。postId 为空（空批次/非目标表）时不记录——这类消息本就无需索引，处理阶段已跳过，不会走到这里。
     */
    public void recordFailure(FlatMessage message, String errorType, int reconsumeTimes) {
        var postIds = handler.affectedPostIds(message);
        LocalDateTime now = LocalDateTime.now();
        for (String postId : postIds) {
            int changed = jdbc.update(
                    "update post_cdc_failures set table_name = ?, type = ?, error_type = ?, reconsume_times = ?, "
                            + "status = ?, occurred_at = ?, updated_at = ? where post_id = ?",
                    message.table(), message.type(), errorType, reconsumeTimes,
                    STATUS_PAUSED, now, now, postId);
            if (changed == 0) {
                jdbc.update("insert into post_cdc_failures (post_id, table_name, type, error_type, reconsume_times, status, occurred_at, updated_at) "
                                + "values (?, ?, ?, ?, ?, ?, ?, ?)",
                        postId, message.table(), message.type(), errorType, reconsumeTimes,
                        STATUS_PAUSED, now, now);
            }
        }
        log.warn("已记录 CDC 索引失败任务：postIds={} errorType={} reconsumeTimes={}", postIds, errorType, reconsumeTimes);
    }

    /** 待重放的失败任务列表（按最近更新排序，上限 100，与互动侧一致）。 */
    public List<Failure> pendingFailures() {
        return jdbc.query("select post_id, table_name, type, error_type, reconsume_times, status, occurred_at "
                        + "from post_cdc_failures where status = ? order by updated_at limit 100",
                (rs, row) -> new Failure(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getInt(5), rs.getString(6), rs.getTimestamp(7).toLocalDateTime()),
                STATUS_PAUSED);
    }

    /**
     * 按 postId 触发重放：按**当前数据库状态**重新索引该帖（回源、查不到则删文档），成功后把失败任务置为已解决。
     *
     * <p>重放幂等：{@link PostIndexService#index} 以 {@code _id=postId} 覆盖写，重复重放只覆盖不产生副本；
     * 数据库中不存在的文档会被 index 的回源兜底删除（已确认决策）。
     *
     * @return 重放后该帖在索引中是否可读（true=已同步到当前态）
     */
    public boolean replay(String postId) {
        var rows = jdbc.query("select status from post_cdc_failures where post_id = ? and status = ?",
                (rs, row) -> rs.getString(1), postId, STATUS_PAUSED);
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("POST_CDC_FAILURE_NOT_FOUND", "待重放的 CDC 失败任务不存在: " + postId);
        }
        try {
            postIndexService.index(postId);
        } catch (Exception failure) {
            // 重放本身失败：保持 PAUSED，累计重试次数并更新时间以便下次再试；不置为已解决（避免误报成功）。
            log.error("CDC 失败任务重放仍失败，保持待重放: postId={}", postId, failure);
            jdbc.update("update post_cdc_failures set reconsume_times = reconsume_times + 1, updated_at = ? "
                            + "where post_id = ? and status = ?",
                    LocalDateTime.now(), postId, STATUS_PAUSED);
            throw failure;
        }
        jdbc.update("update post_cdc_failures set status = ?, updated_at = ? where post_id = ? and status = ?",
                STATUS_RESOLVED, LocalDateTime.now(), postId, STATUS_PAUSED);
        log.info("CDC 失败任务已重放解决: postId={}", postId);
        return true;
    }

    /**
     * 定时补偿扫描：对处于 {@code PAUSED} 的失败任务逐条重放，按当前数据库状态修正索引。
     *
     * <p>每轮按 {@code updated_at} 取一批（上限 {@link #recoveryBatchSize}），逐条调用 {@link #replay}：
     * 重放成功的行由 replay 置为 {@code RESOLVED}；重放仍失败的行保持 {@code PAUSED}，
     * 累计重试次数以便观测——重试节奏由定时任务周期本身节流，避免每轮无意义重复打爆 ES。
     *
     * <p>**扫描本身失败不抛出**：DB/ES 故障等异常只记日志，避免异常冒泡打挂调度线程、影响其他定时任务；
     * 未处理的行留待下轮再试。定时调度入口由 {@link PostCdcFailureRecoveryJob} 承担，本方法只做补偿逻辑、可被直接调用。
     *
     * <p>幂等：只拾取 {@code PAUSED} 行，已 {@code RESOLVED} 的行不再处理；{@link #replay} 本身也以
     * {@code status = PAUSED} 为前置条件，重复重放同一 postId 不会二次置状态或产生副作用。
     *
     * @return 本轮重放成功的任务数
     */
    public int recoverPaused() {
        List<String> postIds;
        try {
            postIds = jdbc.query("select post_id from post_cdc_failures where status = ? order by updated_at limit ?",
                    (rs, row) -> rs.getString(1), STATUS_PAUSED, recoveryBatchSize);
        } catch (RuntimeException scanFailure) {
            // 扫描失败（如 DB 不可用）：只记日志，不抛出，不影响其他定时任务；下轮再试。
            log.error("CDC 失败任务定时补偿扫描失败", scanFailure);
            return 0;
        }
        if (postIds.isEmpty()) {
            return 0;
        }

        int resolved = 0;
        for (String postId : postIds) {
            try {
                replay(postId);
                resolved++;
            } catch (RuntimeException replayFailure) {
                // 单行重放失败：replay 已保持 PAUSED 并累计重试次数、记日志，这里消化异常继续处理其余行。
                log.warn("CDC 失败任务定时补偿重放未成功，保持待重放: postId={}", postId, replayFailure);
            }
        }
        log.info("CDC 失败任务定时补偿完成：扫描={} 已解决={}", postIds.size(), resolved);
        return resolved;
    }
}
