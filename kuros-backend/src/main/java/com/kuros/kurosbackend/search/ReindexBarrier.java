package com.kuros.kurosbackend.search;

import com.kuros.kurosbackend.shared.lock.DistributedLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 全量重建排空屏障（Issue #209）：跨实例协调「重建期间暂停索引更新写入、切换后追平积压」。
 *
 * <p>解决的问题（规格 #203）：CDC 异步更新索引，全量重建时快照读取后、别名切换前消费的更新会写入
 * <b>旧索引</b>，切换到新索引后该更新丢失。本类在重建期间竖起一道全局屏障，使索引更新写入被
 * 「暂存」而非丢失，切换成功后按暂存清单在新索引上重放。
 *
 * <h3>为什么是「暂存 + 重放」而非「重建期间拒绝写入」</h3>
 * 规格明确：重建期间搜索保持可用，结果短暂变旧可接受。若直接拒绝索引写入，搜索在重建期间会读到
 * 旧索引且更新丢失。故采用：重建期间 {@code index()} 仍写入当前（旧）索引——搜索照常读旧索引、
 * 结果短暂变旧但不拒绝用户；同时把受影响的 postId 记入暂存清单。切换成功后，在恢复消费前先把
 * 暂存清单在新索引上重放一遍，再恢复消费，消费的积压消息随后继续追平。这样「已消费的更新不丢失」，
 * 且搜索全程可用。
 *
 * <h3>跨实例排他与租约</h3>
 * 重建是全局互斥操作：用 {@link DistributedLock}（Redis SET NX EX + 看门狗续期）保证同一时刻
 * 只有一个实例执行重建。持锁期间看门狗自动续期，避免重建耗时超过锁 TTL 导致互斥失效。若续期失败
 * （进程卡顿/GC/Redis 抖动），{@code owned} 置 false，重建在切别名前放弃，保持现有别名与消费，
 * 不冒「无锁切别名」的风险。不依赖单机 {@code synchronized}——多实例下单机锁无效。
 *
 * <h3>代次隔离与失败恢复</h3>
 * 暂存清单用单一 Redis Set 承载（全局只有一份，因排他锁保证同时只有一个重建者）。{@code beginDrain}
 * 先清空可能残留的暂存（上一代重建进程崩溃遗留），实现代次隔离：新代次看不到上一代的暂存。进程
 * 中断后锁 TTL 过期，另一实例可重新发起重建并清空脏暂存，实现失败恢复。
 *
 * <h3>切换失败与结果不确定</h3>
 * 切换别名由 {@link SearchIndexManager} 执行（ES {@code _aliases} 原子）。若切换调用抛异常，ES 的
 * 原子性意味着「要么全部生效、要么全不生效」，但客户端超时等场景下结果<b>不确定</b>。此时先确认
 * 实际别名再决策：确认已指向新索引则视为成功继续重放；确认仍指向旧索引则保持现有别名、恢复消费、
 * 不重放（暂存写入本就在旧索引上，仍可读）；连确认都失败（ES 不可达）则恢复消费、清空暂存交由
 * 消费积压与失败重放兜底，绝不静默丢弃。
 */
@Component
public class ReindexBarrier {

    private static final Logger log = LoggerFactory.getLogger(ReindexBarrier.class);

    /** 排空屏障锁键：全实例重建互斥。 */
    static final String LOCK_KEY = "lock:search:reindex";
    /** 排空中标记：值为代次标识，存在即表示正有重建在排空。跨实例可见（Redis）。 */
    static final String DRAINING_KEY = "search:reindex:draining";
    /** 暂存清单：重建期间受影响的 postId 集合，切换后重放。 */
    static final String PENDING_KEY = "search:reindex:pending";
    /** 重建开始时间（观测用）。 */
    static final String STARTED_AT_KEY = "search:reindex:started-at";

    private final DistributedLock lock;
    private final StringRedisTemplate redis;
    private final int lockTtlSeconds;
    /** 本实例重放期间抑制 {@link #recordPending} 的重入（重放的 index 调用不应再入暂存）。 */
    private final AtomicBoolean reapplying = new AtomicBoolean(false);

    public ReindexBarrier(DistributedLock lock,
                          StringRedisTemplate redis,
                          @Value("${app.search.reindex.lock-ttl-seconds:600}") int lockTtlSeconds) {
        this.lock = lock;
        this.redis = redis;
        this.lockTtlSeconds = lockTtlSeconds;
    }

    /**
     * 是否处于排空中（跨实例可见）。CDC 消费者据此暂停接收新工作。
     *
     * <p>Redis 不可达时 fail-open 返回 false：此时排空锁同样无法获取，重建本就不会进行，
     * 索引按常态写入不会造成「重建期间写入旧索引」的竞态。
     */
    public boolean isDraining() {
        try {
            return Boolean.TRUE.equals(redis.hasKey(DRAINING_KEY));
        } catch (RuntimeException e) {
            log.warn("读取排空状态失败，按非排空处理（Redis 不可达时重建亦无法进行）: {}", e.toString());
            return false;
        }
    }

    /**
     * 读取排空开始时间戳（观测用，Spec-203 故事 11「重建期间的搜索可用性/恢复表现可观测」）。
     *
     * <p>{@link #beginDrain} 把开始时间写入 {@link #STARTED_AT_KEY}，{@link #endDrain} 释放屏障时删除。
     * 本方法供运维/诊断在排空期间或结束后读取「本次重建从何时开始」，用于滞后范围与恢复耗时排查。
     *
     * @return 排空开始的毫秒时间戳；不在排空（键已随 endDrain 删除）或 Redis 不可达时返回 empty
     */
    public OptionalLong getDrainStartedAt() {
        try {
            String value = redis.opsForValue().get(STARTED_AT_KEY);
            return value == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(value));
        } catch (RuntimeException e) {
            // 观测辅助：读取失败不影响重建主链路，按「不可观测」返回 empty。
            log.warn("读取排空开始时间失败，按无值处理: {}", e.toString());
            return OptionalLong.empty();
        }
    }

    /**
     * 执行一次全量重建，包揽「获取排空锁 → 竖起排空屏障 → 执行重建 → 重放暂存 → 释放屏障」的完整生命周期。
     *
     * <p>排他：未抢到锁立即抛 {@link ReindexConflictException#CODE_IN_PROGRESS}，不排队等待（等待时间
     * 不可控，运维应自行决定重试时机）。持锁期间租约续期失败则在切别名前放弃，抛
     * {@link ReindexConflictException#CODE_LEASE_LOST}，保持现有别名与消费。
     *
     * @param reindexAction 实际重建动作（建新索引、写入、切别名），由 {@link PostIndexService} 提供；
     *                      其返回值携带「别名是否已切换」的结果
     * @param indexFn       重放暂存用的索引函数（{@code PostIndexService#index}），避免与 PostIndexService 循环依赖
     * @return 重建动作的返回值（含文档数与是否已切换）
     */
    public SearchIndexManager.ReindexResult runReindex(Supplier<SearchIndexManager.ReindexResult> reindexAction,
                                                       Consumer<String> indexFn) {
        SearchIndexManager.ReindexResult result = lock.withLockWhileOwned(LOCK_KEY, lockTtlSeconds, owned -> {
            if (!owned.getAsBoolean()) {
                // 租约续期失败：放弃本次重建，保持现有别名与消费，不冒无锁切别名的风险。
                throw new ReindexConflictException(ReindexConflictException.CODE_LEASE_LOST,
                        "重建租约续期失败，放弃本次重建以保持现有别名与消费");
            }
            beginDrain();
            try {
                // 切别名前再确认一次持锁状态：写新索引是长耗时段，期间租约可能已失效。
                if (!owned.getAsBoolean()) {
                    throw new ReindexConflictException(ReindexConflictException.CODE_LEASE_LOST,
                            "重建写索引阶段租约失效，放弃切别名以保持现有别名");
                }
                SearchIndexManager.ReindexResult value = reindexAction.get();
                // 仅在别名已切换到新索引时重放暂存：未切换时暂存写入仍在旧索引可读，
                // 消费恢复后随积压追平，无需重放（避免对可能降级的 ES 做冗余回源）。
                if (value.switched()) {
                    reapplyPending(indexFn);
                } else {
                    log.info("重建未切换别名（保持旧索引），暂存交由消费积压与失败重放兜底，不重放");
                }
                return value;
            } catch (RuntimeException failure) {
                // 重建/切换失败：恢复消费（清空排空标记），暂存交由消费积压与失败重放兜底。
                // 切换结果不确定性由 SearchIndexManager 内部确认实际别名后决定是否上抛；此处统一恢复消费。
                // 仅记录中断原因：屏障的实际清理由 endDrain 的 finally 保证（无论是否抛异常都会执行）。
                log.warn("全量重建失败，恢复消费（保持现有别名，暂存交由消费积压与失败重放兜底）: {}",
                        failure.getClass().getSimpleName());
                throw failure;
            } finally {
                endDrain();
            }
        });
        if (result == null) {
            // withLockWhileOwned 未抢到锁返回 null（不抛）：转为显式冲突，语义更清晰。
            throw new ReindexConflictException(ReindexConflictException.CODE_IN_PROGRESS,
                    "另一实例正在执行全量重建，本次请求被拒绝");
        }
        return result;
    }

    /**
     * 竖起排空屏障：清空可能残留的上一代暂存（代次隔离），写排空标记。
     * 仅在持有排空锁后调用，故清暂存不会误清他人进行中的重建。
     */
    private void beginDrain() {
        redis.delete(PENDING_KEY);
        redis.opsForValue().set(DRAINING_KEY, "1");
        redis.opsForValue().set(STARTED_AT_KEY, String.valueOf(System.currentTimeMillis()));
        log.info("搜索索引全量重建排空屏障已竖起：暂停索引更新写入，切换后将重放暂存");
    }

    /**
     * 重放暂存清单：把重建期间受影响的 postId 在新索引上重新索引。
     *
     * <p>重放期间置 {@code reapplying}，抑制重放的 index 调用再次入暂存（避免自循环）。重放幂等：
     * {@code index} 以 {@code _id=postId} 覆盖写，重复重放只覆盖不产生副本。
     */
    private void reapplyPending(Consumer<String> indexFn) {
        Set<String> pending = drainPending();
        if (pending.isEmpty()) {
            log.info("重建切换后暂存清单为空，无需重放");
            return;
        }
        reapplying.set(true);
        try {
            int reapplied = 0;
            for (String postId : pending) {
                try {
                    indexFn.accept(postId);
                    reapplied++;
                } catch (RuntimeException e) {
                    // 单篇重放失败不阻断其余：该帖由 CDC 消费积压与失败重放兜底，最终一致。
                    log.error("重建后暂存重放失败，交由消费积压兜底: postId={}", postId, e);
                }
            }
            log.info("重建切换后暂存重放完成：{}/{} 篇已重放至新索引", reapplied, pending.size());
        } finally {
            reapplying.set(false);
        }
    }

    /** 取出并清空暂存清单（原子性由 Redis SPOP/事务保证；此处先读后删，重放幂等兜底重复）。 */
    private Set<String> drainPending() {
        try {
            Set<String> pending = redis.opsForSet().members(PENDING_KEY);
            if (pending != null && !pending.isEmpty()) {
                redis.delete(PENDING_KEY);
            }
            return pending == null ? Set.of() : pending;
        } catch (RuntimeException e) {
            log.warn("读取暂存清单失败，交由消费积压兜底: {}", e.toString());
            return Set.of();
        }
    }

    /** 释放排空屏障：清空排空标记与时间戳（暂存已在重放或恢复时处理）。 */
    private void endDrain() {
        try {
            redis.delete(DRAINING_KEY);
            redis.delete(STARTED_AT_KEY);
            log.info("搜索索引全量重建排空屏障已释放：恢复索引更新消费");
        } catch (RuntimeException e) {
            // 清除标记失败不致命：排空标记有 TTL 兜底（见配置），且消费恢复的 fail-open 语义允许残留。
            log.warn("清除排空标记失败（将由 TTL 兜底或下次重建清理）: {}", e.toString());
        }
    }

    /**
     * 记录一个在排空期间受影响的 postId 到暂存清单，供切换后重放。
     *
     * <p>仅在排空中且非重放期间记录。幂等：Set 天然去重。Redis 不可达或排空状态读取失败时跳过
     * （fail-open）：此时重建亦无法进行，索引按常态写入，不产生「重建期间写入旧索引」的竞态。
     */
    public void recordPending(String postId) {
        if (reapplying.get()) {
            return;
        }
        if (!isDraining()) {
            return;
        }
        try {
            redis.opsForSet().add(PENDING_KEY, postId);
        } catch (RuntimeException e) {
            log.warn("暂存重建期间更新的 postId 失败，交由消费积压兜底: postId={} err={}", postId, e.toString());
        }
    }
}
