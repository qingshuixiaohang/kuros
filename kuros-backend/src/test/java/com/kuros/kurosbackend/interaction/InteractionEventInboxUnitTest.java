package com.kuros.kurosbackend.interaction;

import com.kuros.kurosbackend.interaction.event.InteractionEvent;
import com.kuros.kurosbackend.interaction.event.InteractionType;
import com.kuros.kurosbackend.interaction.service.InteractionEventInbox;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

class InteractionEventInboxUnitTest {
    @Test
    void append幂等只按业务身份校验() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inbox-unit;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table interaction_event_inbox (id bigint auto_increment primary key, operation_id varchar(36) not null unique, post_id varchar(36) not null, user_id varchar(36) not null, operation_type varchar(16) not null, occurred_at bigint not null, status varchar(16) not null, attempts int not null, next_attempt_at timestamp(3) not null, received_at timestamp(3) not null, applied_at timestamp(3), shard_id int not null default 0)");
        var inbox = new InteractionEventInbox(jdbc);
        String operation = "op-1", post = "post-1", user = "user-1";
        inbox.append(new InteractionEvent(operation, post, user, InteractionType.LIKE, 10));
        inbox.append(new InteractionEvent(operation, post, user, InteractionType.LIKE, 20));
        assertThat(jdbc.queryForObject("select count(*) from interaction_event_inbox", Integer.class)).isEqualTo(1);
        assertThatThrownBy(() -> inbox.append(new InteractionEvent(operation, post, "other", InteractionType.LIKE, 30)))
                .isInstanceOf(com.kuros.kurosbackend.shared.exception.AuthRequestException.class);
        assertThat(inbox.snapshotMaxId()).isEqualTo(1);
    }

    @Test
    void 聚合器只在异步功能开启时装配() {
        var condition = com.kuros.kurosbackend.interaction.service.InteractionWindowAggregator.class
                .getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertThat(condition).isNotNull();
        assertThat(condition.name()).containsExactly("app.interaction.async.enabled");
        assertThat(condition.havingValue()).isEqualTo("true");
    }

    @Test
    void 退避期间post查询不返回待处理事件() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inbox-backoff;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table interaction_event_inbox (id bigint auto_increment primary key, operation_id varchar(36) unique, post_id varchar(36), user_id varchar(36), operation_type varchar(16), occurred_at bigint, status varchar(16), attempts int, next_attempt_at timestamp, received_at timestamp, applied_at timestamp, shard_id int not null default 0)");
        jdbc.execute("create table interaction_failures (operation_id varchar(36), post_id varchar(36), status varchar(16))");
        var inbox = new InteractionEventInbox(jdbc);
        var event = new InteractionEvent("backoff", "post", "user", InteractionType.LIKE, 1);
        inbox.append(event);
        inbox.recordAttempt(1, 60_000);
        assertThat(inbox.findPendingDueForShard(inbox.shardOf("post"), 1, 10)).isEmpty();
        assertThat(jdbc.queryForObject("select attempts from interaction_event_inbox where id=1", Integer.class)).isEqualTo(1);
    }

    @Test
    void 退避期间后续事件不会越过前序事件() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inbox-order;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table interaction_event_inbox (id bigint auto_increment primary key, operation_id varchar(36) unique, post_id varchar(36), user_id varchar(36), operation_type varchar(16), occurred_at bigint, status varchar(16), attempts int, next_attempt_at timestamp, received_at timestamp, applied_at timestamp, shard_id int not null default 0)");
        jdbc.execute("create table interaction_failures (operation_id varchar(36), post_id varchar(36), status varchar(16))");
        var inbox = new InteractionEventInbox(jdbc);
        String postId = "backoff-post";
        inbox.append(new InteractionEvent("first", postId, "u1", InteractionType.LIKE, 1));
        inbox.append(new InteractionEvent("second", postId, "u2", InteractionType.LIKE, 2));
        inbox.recordAttempt(1, 60_000);
        assertThat(inbox.findPendingDueForShard(inbox.shardOf(postId), 2, 10)).isEmpty();
        assertThat(inbox.pendingForPostIncludingBackoff(postId))
                .extracting(InteractionEventInbox.WindowEvent::inboxId).containsExactly(1L, 2L);
    }

    @Test
    void 跨分片前序待处理行和暂停失败都会阻止后续分片执行() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inbox-cross-shard-order;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table interaction_event_inbox (id bigint auto_increment primary key, operation_id varchar(36) unique, post_id varchar(36), user_id varchar(36), operation_type varchar(16), occurred_at bigint, status varchar(16), attempts int, next_attempt_at timestamp, received_at timestamp, applied_at timestamp, shard_id int not null default 0)");
        jdbc.execute("create table interaction_failures (operation_id varchar(36), post_id varchar(36), status varchar(16))");
        var inbox = new InteractionEventInbox(jdbc, 16);
        String postId = "backoff-post";
        int routedShard = inbox.shardOf(postId);
        assertThat(routedShard).isNotZero();
        inbox.append(new InteractionEvent("legacy-first", postId, "u1", InteractionType.LIKE, 1));
        inbox.append(new InteractionEvent("routed-later", postId, "u2", InteractionType.LIKE, 2));
        jdbc.update("update interaction_event_inbox set shard_id=0 where operation_id='legacy-first'");
        inbox.recordAttempt(1, 60_000);

        assertThat(inbox.findPendingDueForShard(routedShard, inbox.snapshotMaxId(), 10)).isEmpty();
        assertThat(inbox.findActiveShards(inbox.snapshotMaxId())).isEmpty();

        inbox.append(new InteractionEvent("paused-event", "paused-post", "u3", InteractionType.LIKE, 3));
        jdbc.update("insert into interaction_failures(operation_id, post_id, status) values ('paused-event', 'paused-post', 'PAUSED')");
        assertThat(inbox.findPendingDueForShard(inbox.shardOf("paused-post"), inbox.snapshotMaxId(), 10)).isEmpty();
    }

    @Test
    void 清理只删除保留期外的APPLIED行() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inbox-retention;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table interaction_event_inbox (id bigint auto_increment primary key, operation_id varchar(36) not null unique, post_id varchar(36) not null, user_id varchar(36) not null, operation_type varchar(16) not null, occurred_at bigint not null, status varchar(16) not null, attempts int not null, next_attempt_at timestamp(3) not null, received_at timestamp(3) not null, applied_at timestamp(3), shard_id int not null default 0)");
        var inbox = new InteractionEventInbox(jdbc);
        inbox.append(new InteractionEvent("applied-old", "post", "u1", InteractionType.LIKE, 1));
        inbox.append(new InteractionEvent("paused", "post", "u2", InteractionType.LIKE, 2));
        inbox.append(new InteractionEvent("applied-new", "post", "u3", InteractionType.LIKE, 3));
        inbox.append(new InteractionEvent("pending", "post", "u4", InteractionType.LIKE, 4));
        jdbc.update("update interaction_event_inbox set status = 'APPLIED', applied_at = timestamp '2020-01-01 00:00:00' where id = 1");
        jdbc.update("update interaction_event_inbox set status = 'PAUSED', applied_at = timestamp '2020-01-01 00:00:00' where id = 2");
        jdbc.update("update interaction_event_inbox set status = 'APPLIED', applied_at = current_timestamp where id = 3");

        assertThat(inbox.deleteAppliedBefore(java.time.LocalDateTime.of(2025, 1, 1, 0, 0))).isEqualTo(1);
        assertThat(jdbc.queryForList("select operation_id from interaction_event_inbox order by id", String.class))
                .containsExactly("paused", "applied-new", "pending");
        assertThat(inbox.pendingCountForPost("post")).isEqualTo(1);
    }

    @Test
    void 分片路由稳定且覆盖Integer最小哈希边界() {
        int shardCount = 16;
        int first = InteractionEventInbox.shardOf("same-post", shardCount);
        assertThat(InteractionEventInbox.shardOf("same-post", shardCount)).isEqualTo(first);
        assertThat(first).isBetween(0, shardCount - 1);
        assertThat("polygenelubricants".hashCode()).isEqualTo(Integer.MIN_VALUE);
        assertThat(InteractionEventInbox.shardOf("polygenelubricants", shardCount)).isZero();
    }

    @Test
    void 活跃分片排除暂停帖子及前序退避帖子() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inbox-active-shards;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table interaction_event_inbox (id bigint auto_increment primary key, operation_id varchar(36) unique, post_id varchar(36), user_id varchar(36), operation_type varchar(16), occurred_at bigint, status varchar(16), attempts int, next_attempt_at timestamp, received_at timestamp, applied_at timestamp, shard_id int not null default 0)");
        jdbc.execute("create table interaction_failures (operation_id varchar(36), post_id varchar(36), status varchar(16))");
        var inbox = new InteractionEventInbox(jdbc, 8);
        inbox.append(new InteractionEvent("paused", "paused-post", "u1", InteractionType.LIKE, 1));
        jdbc.update("insert into interaction_failures(operation_id, post_id, status) values ('paused', 'paused-post', 'PAUSED')");
        inbox.append(new InteractionEvent("backoff-first", "backoff-post", "u2", InteractionType.LIKE, 2));
        inbox.append(new InteractionEvent("backoff-later", "backoff-post", "u3", InteractionType.LIKE, 3));
        inbox.recordAttempt(2, 60_000);
        inbox.append(new InteractionEvent("runnable", "runnable-post", "u4", InteractionType.LIKE, 4));

        assertThat(inbox.findActiveShards(inbox.snapshotMaxId())).containsExactly(inbox.shardOf("runnable-post"));
    }

    @Test
    void 分片查询只返回目标分片且清理按批次删净() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inbox-shard-cleanup;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table interaction_event_inbox (id bigint auto_increment primary key, operation_id varchar(36) unique, post_id varchar(36), user_id varchar(36), operation_type varchar(16), occurred_at bigint, status varchar(16), attempts int, next_attempt_at timestamp, received_at timestamp, applied_at timestamp, shard_id int not null default 0)");
        jdbc.execute("create table interaction_failures (operation_id varchar(36), post_id varchar(36), status varchar(16))");
        var inbox = new InteractionEventInbox(jdbc, 4, 2);
        inbox.append(new InteractionEvent("target", "target-post", "u1", InteractionType.LIKE, 1));
        inbox.append(new InteractionEvent("other", "other-post", "u2", InteractionType.LIKE, 2));
        inbox.append(new InteractionEvent("pending-extra", "pending-post", "u3", InteractionType.LIKE, 3));
        int targetShard = inbox.shardOf("target-post");
        assertThat(inbox.findPendingDueForShard(targetShard, inbox.snapshotMaxId(), 10))
                .extracting(event -> event.event().eventId()).contains("target").doesNotContain("other");
        for (int i = 0; i < 5; i++) {
            String op = "old-" + i;
            inbox.append(new InteractionEvent(op, "post-" + i, "user-" + i, InteractionType.LIKE, i));
            jdbc.update("update interaction_event_inbox set status='APPLIED', applied_at=timestamp '2020-01-01 00:00:00' where operation_id=?", op);
        }
        jdbc.update("update interaction_event_inbox set status='APPLIED', applied_at=current_timestamp where operation_id='other'");
        jdbc.update("update interaction_event_inbox set status='PAUSED' where operation_id='target'");

        assertThat(inbox.deleteAppliedBefore(java.time.LocalDateTime.of(2025, 1, 1, 0, 0), 2)).isEqualTo(5);
        assertThat(jdbc.queryForList("select operation_id from interaction_event_inbox order by operation_id", String.class))
                .containsExactly("other", "pending-extra", "target");
    }

    @Test
    void 配置校验拒绝非正分片线程数和清理批次() {
        for (int[] invalid : java.util.List.of(new int[]{0, 4, 500}, new int[]{-1, 4, 500},
                new int[]{16, 0, 500}, new int[]{16, -1, 500}, new int[]{16, 4, 0}, new int[]{16, 4, -1})) {
            assertThatThrownBy(() -> new com.kuros.kurosbackend.interaction.event.InteractionWindowSettingsValidator(
                    true, "window", invalid[0], invalid[1], invalid[2])).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void 配置校验拒绝异步关闭的窗口模式及非法模式() {
        assertThatCode(() -> new com.kuros.kurosbackend.interaction.event.InteractionWindowSettingsValidator(false, "legacy")).doesNotThrowAnyException();
        assertThatThrownBy(() -> new com.kuros.kurosbackend.interaction.event.InteractionWindowSettingsValidator(false, "window"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("app.interaction.async.enabled=false");
        assertThatThrownBy(() -> new com.kuros.kurosbackend.interaction.event.InteractionWindowSettingsValidator(true, "windwo"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("legacy, window, or drain");
    }
}
