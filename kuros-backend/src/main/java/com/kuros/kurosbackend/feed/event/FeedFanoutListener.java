package com.kuros.kurosbackend.feed.event;

import com.kuros.kurosbackend.feed.redis.FeedTimelineStore;
import com.kuros.kurosbackend.user.client.UserDirectoryFacade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.List;

/**
 * 帖子发布后的 Feed 扇出监听器。
 *
 * 触发时机：@TransactionalEventListener(phase = AFTER_COMMIT)
 * → 只在发帖事务**成功提交后**才执行，保证粉丝 timeline 推入的 postId 在 DB 已可查。
 *
 * 扇出逻辑：
 * 1. 经 Feign 按游标读取所有粉丝 ID，每批最多 500 条。
 * 2. 用户域禁止自关注，因此作者不会出现在自己的粉丝列表。
 * 3. 批量 ZADD 到每个粉丝的 timeline ZSet（Pipeline 一次 RTT）。
 *
 * 降级策略：Feign 调用失败 / Redis 写入失败 → log.warn 跳过，**不影响发帖成功响应**。
 * 发帖是用户主路径（同步返回 201），feed 扇出是"best-effort"（粉丝下次刷新时可能看到也可能看不到）。
 * 大量粉丝场景可评估推拉混合；具体阈值需根据负载测量确定。
 */
@Component
public class FeedFanoutListener {

    private static final Logger log = LoggerFactory.getLogger(FeedFanoutListener.class);

    private final UserDirectoryFacade userDirectory;
    private final FeedTimelineStore timelineStore;

    public FeedFanoutListener(UserDirectoryFacade userDirectory, FeedTimelineStore timelineStore) {
        this.userDirectory = userDirectory;
        this.timelineStore = timelineStore;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onPostPublished(PostPublishedEvent event) {
        try {
            List<String> followerIds = fetchFollowerIds(event.authorId());
            if (followerIds.isEmpty()) {
                log.debug("帖子 {} 作者 {} 无粉丝，跳过扇出", event.postId(), event.authorId());
                return;
            }
            timelineStore.pushToTimelines(event.postId(), event.authorId(), event.publishedAt(), followerIds);
            log.info("帖子 {} 扇出到 {} 个粉丝的 timeline", event.postId(), followerIds.size());
        } catch (Exception exception) {
            // 降级：扇出失败不影响发帖成功响应（best-effort）
            log.warn("帖子 {} 扇出失败（降级跳过）：{}", event.postId(), exception.getMessage());
        }
    }

    /** 获取全部粉丝后再扇出；分页失败交由监听器按原有策略记录并跳过。 */
    List<String> fetchFollowerIds(String authorId) {
        return new ArrayList<>(userDirectory.followerIds(authorId));
    }
}
