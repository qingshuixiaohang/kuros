package com.kuros.kurosbackend.search.cdc;

import com.kuros.kurosbackend.search.ReindexBarrier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * CDC 消费决策服务（Issue #208）：为单条已反序列化的变更给出「确认 / 挂起」决策，是
 * 「索引处理失败不得静默确认」决策的核心。
 *
 * <p>放在处理层而非直接写在监听器里：判定逻辑（什么情况挂起、何时记失败任务、记录也失败怎么办）
 * 是纯逻辑、与 RocketMQ 无关，抽出后可用 mock 做确定性单测（见 {@code PostCdcConsumeServiceTest}），
 * 监听器只负责「把 {@link ConsumeStatus} 翻译成 {@code ConsumeOrderlyStatus}」。
 *
 * <p>失败语义（对齐互动侧 {@code InteractionStreamConfig} 的暂停模式，但修正其「重投达上限后仍无限挂起」）：
 * <ol>
 *   <li>处理成功 → {@link ConsumeStatus#SUCCESS}（确认，位点前进）。</li>
 *   <li>处理抛业务异常（用户服务不可用 / ES 写失败等）且重投次数未达上限 → {@link ConsumeStatus#SUSPEND}
 *       挂起当前队列，RocketMQ 会重投，实现**有限次数自动重试**。</li>
 *   <li>重投次数达上限 → 写入失败任务（{@link PostCdcFailureService#recordFailure}）后
 *       {@link ConsumeStatus#SUCCESS} 确认，避免无限挂起阻塞队列；失败已落库，由管理员触发重放，
 *       故不是静默确认（有记录 + 告警日志）。</li>
 *   <li>连记录失败都失败（如 DB 不可用）→ 保持 {@link ConsumeStatus#SUSPEND}：失败未落库就确认等于
 *       静默丢失，必须继续重试，直到能处理成功或能记录失败。</li>
 * </ol>
 *
 * <p>反序列化失败（消息体非法 JSON）不经过本方法——那时还没有 {@link FlatMessage} 可传，
 * 由监听器直接返回挂起（见 {@code PostCdcStreamConfig}），同样不得静默确认。
 *
 * <p>重建排空期间（Issue #209）：{@link ReindexBarrier#isDraining()} 为真时返回
 * {@link ConsumeStatus#SUSPEND} 挂起当前队列，不消费、不确认，让消息留在队列积压，
 * 待重建切换成功后由 {@link PostIndexService#reindexAll()} 在重放暂存后恢复消费追平。
 */
@Service
public class PostCdcConsumeService {

    private static final Logger log = LoggerFactory.getLogger(PostCdcConsumeService.class);

    private final PostCdcHandler handler;
    private final PostCdcFailureService failureService;
    private final ReindexBarrier reindexBarrier;
    private final int maxReconsumeTimes;

    public PostCdcConsumeService(PostCdcHandler handler,
                                 PostCdcFailureService failureService,
                                 ReindexBarrier reindexBarrier,
                                 @Value("${app.search.cdc.max-reconsume-times:3}") int maxReconsumeTimes) {
        this.handler = handler;
        this.failureService = failureService;
        this.reindexBarrier = reindexBarrier;
        this.maxReconsumeTimes = maxReconsumeTimes;
    }

    /**
     * 处理一条变更并返回消费决策。
     *
     * @param message        已反序列化的变更（可为 null，空批次/空消息直接确认）
     * @param reconsumeTimes 当前消息的重投次数（RocketMQ 提供，从 0 开始）
     */
    public ConsumeStatus consume(FlatMessage message, int reconsumeTimes) {
        if (message == null) {
            return ConsumeStatus.SUCCESS;
        }
        // 重建排空期间：不消费、不确认，挂起队列等待重建完成（Issue #209 排空屏障）。
        // 重建切换后由 reindexAll 重放暂存并恢复消费，积压消息随后追平。
        if (reindexBarrier.isDraining()) {
            return ConsumeStatus.SUSPEND;
        }
        try {
            handler.handle(message);
            return ConsumeStatus.SUCCESS;
        } catch (Exception failure) {
            // 业务异常不向上抛——抛给监听器只会被 binder 吞成成功（静默确认）。这里自行分类处理。
            if (reconsumeTimes < maxReconsumeTimes) {
                // 未达上限：挂起重投，给瞬时故障（DB/Feign/ES 抖动）自愈机会。
                log.warn("CDC 索引处理失败，挂起重投（第 {} 次，上限 {}）: postIds={}",
                        reconsumeTimes + 1, maxReconsumeTimes, logLabelFor(message), failure);
                return ConsumeStatus.SUSPEND;
            }
            // 达上限：记录失败任务后确认，交由管理员重放，避免无限挂起阻塞队列。
            try {
                failureService.recordFailure(message, failure.getClass().getName(), reconsumeTimes);
                log.error("CDC 索引处理重试 {} 次仍失败，已记录失败任务待重放: postIds={}",
                        reconsumeTimes + 1, logLabelFor(message), failure);
                return ConsumeStatus.SUCCESS;
            } catch (Exception recordingFailure) {
                // 记录也失败：失败未落库，确认即静默丢失——保持挂起继续重试。
                log.error("CDC 失败任务记录也失败，保持挂起重试（未确认）: postIds={}",
                        logLabelFor(message), recordingFailure);
                return ConsumeStatus.SUSPEND;
            }
        }
    }

    /** 从变更里取一段日志标签（首个变更行或表:类型），仅用于日志（失败时可能数据不全，故保守取首个）。 */
    private String logLabelFor(FlatMessage message) {
        try {
            List<Map<String, String>> rows = message.data();
            if (rows == null || rows.isEmpty()) {
                return message.table() + ":" + message.type();
            }
            return String.valueOf(rows.get(0));
        } catch (Exception ignored) {
            return message.table() + ":" + message.type();
        }
    }
}
