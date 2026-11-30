package com.kuros.kurosbackend.search.cdc;

/**
 * CDC 单条变更的消费决策结果（Issue #208）。
 *
 * <p>这是「索引处理失败不得静默确认」决策在消费配置层的抽象：消费监听器据本状态决定
 * 向 RocketMQ 返回确认还是挂起，与具体 binder/消费者类型解耦，便于在 {@link PostCdcConsumeService}
 * 做纯逻辑单测（无需 broker）。
 */
public enum ConsumeStatus {
    /** 已处理（或已记录失败任务），可确认提交位点。 */
    SUCCESS,
    /** 处理未完成，挂起当前队列等待重投，不确认位点。 */
    SUSPEND
}
