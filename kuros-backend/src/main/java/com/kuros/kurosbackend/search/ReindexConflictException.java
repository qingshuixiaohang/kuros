package com.kuros.kurosbackend.search;

/**
 * 全量重建冲突异常（Issue #209）：另一实例正持有排空屏障锁，或本次重建租约已失效，
 * 本次重建请求被拒绝。
 *
 * <p>映射为 HTTP 409：重建是互斥的重操作，并发请求不应排队等待（等待时间不可控），
 * 应立即告知调用方「已有重建在进行」或「租约失效需重试」，由运维决定重试时机。
 *
 * <p>两类触发场景共用本异常、以 {@code code} 区分：
 * <ul>
 *   <li>{@code REINDEX_IN_PROGRESS}：已有实例持有排空屏障锁，跨实例排他生效。</li>
 *   <li>{@code REINDEX_LEASE_LOST}：本次重建持锁期间租约续期失败（进程卡顿/GC/Redis 抖动），
 *       放弃本次重建以保持现有别名与消费，避免在不确定状态下切别名。</li>
 * </ul>
 */
public class ReindexConflictException extends RuntimeException {

    public static final String CODE_IN_PROGRESS = "REINDEX_IN_PROGRESS";
    public static final String CODE_LEASE_LOST = "REINDEX_LEASE_LOST";

    private final String code;

    public ReindexConflictException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
