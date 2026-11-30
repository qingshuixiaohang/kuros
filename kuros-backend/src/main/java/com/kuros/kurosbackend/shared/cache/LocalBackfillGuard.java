package com.kuros.kurosbackend.shared.cache;

import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地缓存（L1）回填保护（Issue #206 / #202 规格）：防止「读出旧值 → 本节点失效 → 恢复回填」
 * 交错下把旧值装回本地缓存。
 *
 * 为什么 #205 的版本栅栏覆盖不到这个本地交错？
 * 版本栅栏在 L2 回填侧原子复核「内容键写入」时的代数，能拦住跨节点的 ABA 回填污染。但它看不到
 * 「本节点」的本地失效：一个读请求已经从 L2（或 DB）读出旧值、暂存在线程栈上，此时本节点执行了
 * 一次本地失效（写路径 {@code evict} 的清 L1，或 pub/sub 监听清 L1），版本栅栏根本没参与——
 * 本节点失效只清 L1、不碰 L2 版本键。等读请求恢复、准备把旧值写回 L1 时，版本栅栏无从判断，
 * 旧值于是被装回本节点 L1，在 L1 TTL（10s）内持续读到旧值。本地代数机制把「本节点失效」这一
 * 事件纳入协调：回填前记录代数，回填时在同一分段锁下复核，代数变了就不写。
 *
 * 设计：固定数量（{@value #STRIPES}）的本地分段锁，按 key 的哈希选段，每个分段维护一个单调递增
 * 的代数（epoch）。用分段而非单把全局锁：失效与回填的临界区极短（仅代数读写与 L1 清除/写入），
 * 分段把不同 key 的失效/回填错开，避免全局锁把整个进程的缓存操作串行化。
 *
 * 正确性与取舍：
 * - 代数在分段锁下推进，回填的代数复核也在同一分段锁下完成——同一分段内的失效与回填严格有序，
 *   因此「失效发生在回填快照之后、写入之前」的交错必然被检出，旧值被跳过。
 * - 分段碰撞（两个 key 哈希到同一段）只会导致「不相关 key 的失效使回填多跳过一次」，
 *   绝不会导致错误回填——代数是单调递增的，多跳一次最坏是少写一次 L1（下次读再重建即可），
 *   而写错旧值是被彻底排除的。这正是「分段碰撞可导致额外跳过、不导致错误回填」的保证。
 * - 临界区只做代数读写与 L1 清除/写入，不访问网络或数据库：锁内无 Redis、无 DB。网络/DB 往返
 *   （L2 读写、查库）都发生在快照之前或复核之前的窗口里，不受分段锁约束，避免持锁做远程调用。
 * - 结构是有界且固定大小的：{@value #STRIPES} 把锁与 {@link AtomicLong} 代数，进程生命周期内
 *   不随 key 增长，无需回收。
 */
public final class LocalBackfillGuard {

    /** 本地分段数。固定常量，进程内不随 key 增长，是有界结构的回收保证。 */
    static final int STRIPES = 64;

    /** 分段哈希的命名空间分隔符：避免 cacheName 与 key 拼接时不同组合碰撞到同一哈希。 */
    private static final char SEPARATOR = '\u0001';

    private final ReentrantLock[] locks = new ReentrantLock[STRIPES];
    private final AtomicLong[] generations = new AtomicLong[STRIPES];

    public LocalBackfillGuard() {
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new ReentrantLock();
            generations[i] = new AtomicLong();
        }
    }

    /**
     * 开始一次本地回填：在临界区外记录当前代数，作为回填前的快照。
     * 调用方随后去做网络/数据库往返（L2 写、查库），完成后用 {@link #commitBackfill} 复核。
     * 快照本身不持锁（读 {@link AtomicLong} 无锁），网络往返不在锁内。
     *
     * @return 回填前快照的代数
     */
    public long beginBackfill(String cacheName, String key) {
        return generations[segment(cacheName, key)].get();
    }

    /**
     * 完成一次本地回填：在分段锁的短临界区内复核代数是否仍是快照值，未变才执行写入。
     * 代数已变（期间发生过同分段的本地失效）则跳过写入。锁内只做代数比较与 {@code write}，
     * 不做任何网络或数据库访问。
     *
     * @param epoch {@link #beginBackfill} 记录的回填前快照
     * @param write 代数未变时执行的 L1 写入（由调用方传入，锁内仅调用一次）
     * @return true 表示代数未变、已写入；false 表示期间发生过本地失效、已跳过写入
     */
    public boolean commitBackfill(String cacheName, String key, long epoch, Runnable write) {
        int segment = segment(cacheName, key);
        ReentrantLock lock = locks[segment];
        lock.lock();
        try {
            if (generations[segment].get() != epoch) {
                return false;
            }
            write.run();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 本地失效：在同一分段锁下推进代数并清除 L1。锁内只做代数推进与 L1 清除，不访问网络或数据库。
     * 供写路径 {@code evict} 与 pub/sub 监听清 L1 共用——两者都是「本节点 L1 失效」，都必须推进
     * 代数，否则同分段的并发回填无法感知失效。
     *
     * @param evictLocal L1 清除动作（锁内调用一次）
     */
    public void invalidate(String cacheName, String key, Runnable evictLocal) {
        int segment = segment(cacheName, key);
        ReentrantLock lock = locks[segment];
        lock.lock();
        try {
            generations[segment].incrementAndGet();
            evictLocal.run();
        } finally {
            lock.unlock();
        }
    }

    private static int segment(String cacheName, String key) {
        String combined = cacheName + SEPARATOR + key;
        // 用位与取模（h & (STRIPES - 1)）而非 %：STRIPES 为 2 的幂时等价且无负数取模开销，
        // 负哈希经位与后自动落到合法段。
        return (combined.hashCode() & 0x7fffffff) & (STRIPES - 1);
    }
}
