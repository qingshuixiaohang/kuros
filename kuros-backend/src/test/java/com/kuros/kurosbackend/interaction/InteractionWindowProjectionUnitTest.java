package com.kuros.kurosbackend.interaction;

import com.kuros.kurosbackend.interaction.event.InteractionEvent;
import com.kuros.kurosbackend.interaction.event.InteractionType;
import com.kuros.kurosbackend.interaction.redis.InteractionRedisStore;
import com.kuros.kurosbackend.interaction.repository.PostFavoriteRepository;
import com.kuros.kurosbackend.interaction.repository.PostLikeRepository;
import com.kuros.kurosbackend.interaction.service.InteractionCrashPoint;
import com.kuros.kurosbackend.interaction.service.InteractionEventInbox;
import com.kuros.kurosbackend.interaction.service.InteractionProjectionService;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class InteractionWindowProjectionUnitTest {
    private JdbcTemplate jdbc;
    private InteractionEventInbox inbox;
    private InteractionProjectionService projection;
    private InteractionCrashPoint crash;
    private CommunityPostRepository posts;
    private static final String POST = "post-1";

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:window-projection;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("drop all objects");
        jdbc.execute("create table posts (id varchar(36) primary key, like_count bigint default 0, favorite_count bigint default 0, interaction_count_version bigint default 0)");
        jdbc.execute("create table interaction_operations (operation_id varchar(36) primary key, post_id varchar(36), user_id varchar(36), operation_type varchar(16), applied_at timestamp not null, cache_pending boolean default true)");
        jdbc.execute("create table post_likes (user_id varchar(36), post_id varchar(36), created_at timestamp not null, primary key(user_id, post_id))");
        jdbc.execute("create table post_favorites (user_id varchar(36), post_id varchar(36), created_at timestamp not null, primary key(user_id, post_id))");
        jdbc.execute("create table interaction_event_inbox (id bigint auto_increment primary key, operation_id varchar(36) unique, post_id varchar(36), user_id varchar(36), operation_type varchar(16), occurred_at bigint, status varchar(16), attempts int default 0, next_attempt_at timestamp, received_at timestamp, applied_at timestamp, shard_id int not null default 0)");
        jdbc.execute("create table interaction_failures (operation_id varchar(36), post_id varchar(36), user_id varchar(36), operation_type varchar(16), occurred_at bigint, error_type varchar(100), status varchar(16), updated_at timestamp)");
        jdbc.update("insert into posts(id, like_count, favorite_count) values (?, 0, 0)", POST);
        inbox = new InteractionEventInbox(jdbc);
        crash = mock(InteractionCrashPoint.class);
        posts = mock(CommunityPostRepository.class);
        projection = new InteractionProjectionService(mock(PostLikeRepository.class), mock(PostFavoriteRepository.class),
                posts, new TransactionTemplate(new DataSourceTransactionManager(source)),
                mock(InteractionRedisStore.class), jdbc, crash, inbox);
    }

    @Test
    void 净变化和两种kind分别处理且重放幂等() {
        String user = "user-1";
        var like = new InteractionEvent("like-1", POST, user, InteractionType.LIKE, 10);
        var unlike = new InteractionEvent("unlike-1", POST, user, InteractionType.UNLIKE, 20);
        var favorite = new InteractionEvent("favorite-1", POST, user, InteractionType.FAVORITE, 30);
        var events = append(like, unlike, favorite);
        projection.applyWindow(POST, events);
        assertThat(jdbc.queryForObject("select count(*) from post_likes", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from post_favorites", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from interaction_operations", Integer.class)).isEqualTo(3);
        verify(posts, never()).incrementLikeCountBy(POST, 1);
        verify(posts).incrementFavoriteCountBy(POST, 1);
        assertThat(jdbc.queryForObject("select count(*) from interaction_event_inbox where status='APPLIED'", Integer.class)).isEqualTo(3);
        projection.applyWindow(POST, events);
        assertThat(jdbc.queryForObject("select count(*) from interaction_operations", Integer.class)).isEqualTo(3);
    }

    @Test
    void legacyApply仍经过三个崩溃边界() {
        var event = new InteractionEvent("legacy-op", POST, "legacy-user", InteractionType.LIKE, 10);
        projection.apply(event);
        verify(crash).reached(InteractionCrashPoint.BEFORE_COMMIT, event.eventId());
        verify(crash).reached(InteractionCrashPoint.AFTER_COMMIT, event.eventId());
        verify(crash).reached(InteractionCrashPoint.AFTER_INVALIDATE, event.eventId());
    }

    @Test
    void 窗口内每个事件都暴露AFTER_COMMIT边界() {
        var first = new InteractionEvent("window-crash-1", POST, "u1", InteractionType.LIKE, 10);
        var second = new InteractionEvent("window-crash-2", POST, "u2", InteractionType.LIKE, 11);
        projection.applyWindow(POST, append(first, second));
        verify(crash).reached(InteractionCrashPoint.AFTER_COMMIT, first.eventId());
        verify(crash).reached(InteractionCrashPoint.AFTER_COMMIT, second.eventId());
    }

    @Test
    void 事务内失败会回滚操作关系并保持inboxPending() {
        var like = new InteractionEvent("rollback-like", POST, "user-2", InteractionType.LIKE, 10);
        var events = append(like);
        doAnswer(invocation -> { throw new IllegalStateException("injected before commit"); })
                .when(crash).reached(InteractionCrashPoint.BEFORE_COMMIT, like.eventId());
        assertThatThrownBy(() -> projection.applyWindow(POST, events)).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("select count(*) from interaction_operations", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from post_likes", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select status from interaction_event_inbox where operation_id=?", String.class, like.eventId())).isEqualTo("PENDING");
    }

    @Test
    void 恢复失败事件会先保持同帖inbox顺序并更新状态() {
        var e1 = new InteractionEvent("seq-1", POST, "u1", InteractionType.LIKE, 1);
        var e2 = new InteractionEvent("seq-2", POST, "u2", InteractionType.LIKE, 2);
        var e3 = new InteractionEvent("seq-3", POST, "u3", InteractionType.LIKE, 3);
        var rows = append(e1, e2, e3);
        var target = rows.get(1);
        projection.applyWindow(POST, java.util.List.of(rows.get(0)));
        projection.recordFailure(e2, "test");
        jdbc.update("update interaction_event_inbox set status='PAUSED' where operation_id=?", e2.eventId());
        projection.resumeFailure(e2.eventId());
        assertThat(jdbc.queryForObject("select status from interaction_event_inbox where operation_id=?", String.class, e2.eventId())).isEqualTo("APPLIED");
        assertThat(jdbc.queryForObject("select status from interaction_failures where operation_id=?", String.class, e2.eventId())).isEqualTo("RESOLVED");
        projection.applyWindow(POST, java.util.List.of(rows.get(2)));
        assertThat(jdbc.queryForObject("select count(*) from interaction_operations", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from post_likes where post_id=?", Integer.class, POST)).isEqualTo(3);
        verify(posts, times(3)).incrementLikeCountBy(eq(POST), eq(1));
        assertThat(target.inboxId()).isLessThan(rows.get(2).inboxId());
    }

    @Test
    void recordFailure重复调用只保留一条失败记录() {
        var event = new InteractionEvent("failed-op", POST, "u-fail", InteractionType.LIKE, 12);
        projection.recordFailure(event, "first");
        projection.recordFailure(event, "again");
        assertThat(jdbc.queryForObject("select count(*) from interaction_failures where operation_id=?", Integer.class, event.eventId())).isEqualTo(1);
        assertThat(projection.isPostBlocked(POST)).isTrue();
    }

    @Test
    void pauseEvent原子且重复调用保持暂停状态() {
        var event = new InteractionEvent("paused-op", POST, "u-paused", InteractionType.LIKE, 13);
        inbox.append(event);
        long id = jdbc.queryForObject("select id from interaction_event_inbox where operation_id=?", Long.class, event.eventId());
        projection.pauseEvent(event, id, "injected");
        projection.pauseEvent(event, id, "injected-again");
        assertThat(jdbc.queryForObject("select status from interaction_event_inbox where id=?", String.class, id)).isEqualTo("PAUSED");
        assertThat(jdbc.queryForObject("select status from interaction_failures where operation_id=?", String.class, event.eventId())).isEqualTo("PAUSED");
        assertThat(jdbc.queryForObject("select count(*) from interaction_failures where operation_id=?", Integer.class, event.eventId())).isEqualTo(1);
    }

    private java.util.List<InteractionEventInbox.WindowEvent> append(InteractionEvent... events) {
        for (var event : events) inbox.append(event);
        return jdbc.query("select id, operation_id, post_id, user_id, operation_type, occurred_at from interaction_event_inbox order by id",
                (rs, n) -> new InteractionEventInbox.WindowEvent(rs.getLong(1), new InteractionEvent(rs.getString(2), rs.getString(3), rs.getString(4), InteractionType.valueOf(rs.getString(5)), rs.getLong(6))));
    }
}
