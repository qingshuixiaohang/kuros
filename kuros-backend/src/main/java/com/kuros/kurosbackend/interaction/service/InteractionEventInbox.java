package com.kuros.kurosbackend.interaction.service;

import com.kuros.kurosbackend.interaction.event.InteractionEvent;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

@Service
public class InteractionEventInbox {
    private final JdbcTemplate jdbc;

    public InteractionEventInbox(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void append(InteractionEvent event) {
        LocalDateTime now = LocalDateTime.now();
        try {
            jdbc.update("insert into interaction_event_inbox (operation_id, post_id, user_id, operation_type, occurred_at, status, attempts, next_attempt_at, received_at) values (?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                    event.eventId(), event.postId(), event.userId(), event.type().name(), event.occurredAt(), now, now);
        } catch (DuplicateKeyException duplicate) {
            var rows = jdbc.query("select post_id, user_id, operation_type from interaction_event_inbox where operation_id = ?",
                    (rs, n) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, event.eventId());
            if (rows.isEmpty() || !event.postId().equals(rows.getFirst()[0]) || !event.userId().equals(rows.getFirst()[1])
                    || !event.type().name().equals(rows.getFirst()[2])) {
                throw new com.kuros.kurosbackend.shared.exception.AuthRequestException("INTERACTION_OPERATION_CONFLICT", "操作编号已绑定其他互动");
            }
        }
    }

    public long snapshotMaxId() {
        Long id = jdbc.queryForObject("select coalesce(max(id), 0) from interaction_event_inbox where status = 'PENDING'", Long.class);
        return id == null ? 0 : id;
    }

    public List<WindowEvent> findPendingDueAfterId(long maxId, int limit) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        return jdbc.query("select i.id, i.operation_id, i.post_id, i.user_id, i.operation_type, i.occurred_at from interaction_event_inbox i where i.status = 'PENDING' and i.next_attempt_at <= ? and i.id <= ? and not exists (select 1 from interaction_failures f where f.post_id = i.post_id and f.status = 'PAUSED') and not exists (select 1 from interaction_event_inbox earlier where earlier.post_id = i.post_id and earlier.status = 'PENDING' and earlier.id < i.id and earlier.next_attempt_at > ?) order by i.id limit ?",
                (rs, n) -> new WindowEvent(rs.getLong(1), new InteractionEvent(rs.getString(2), rs.getString(3), rs.getString(4),
                        com.kuros.kurosbackend.interaction.event.InteractionType.valueOf(rs.getString(5)), rs.getLong(6))), now, maxId, now, limit);
    }

    public void markApplied(List<Long> ids) {
        if (!ids.isEmpty()) jdbc.batchUpdate("update interaction_event_inbox set status = 'APPLIED', applied_at = ? where id = ?", ids, ids.size(), (ps, id) -> { ps.setTimestamp(1, Timestamp.valueOf(LocalDateTime.now())); ps.setLong(2, id); });
    }

    public int recordAttempt(long id, long backoffMs) {
        return jdbc.update("update interaction_event_inbox set attempts = attempts + 1, next_attempt_at = ? where id = ? and status = 'PENDING'",
                Timestamp.valueOf(LocalDateTime.now().plusNanos(backoffMs * 1_000_000)), id);
    }

    public void markPaused(long id) {
        jdbc.update("update interaction_event_inbox set status = 'PAUSED' where id = ? and status = 'PENDING'", id);
    }

    public int attempts(long id) {
        Integer attempts = jdbc.queryForObject("select attempts from interaction_event_inbox where id = ?", Integer.class, id);
        return attempts == null ? 0 : attempts;
    }

    public List<WindowEvent> pendingForPost(String postId) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        return jdbc.query("select i.id, i.operation_id, i.post_id, i.user_id, i.operation_type, i.occurred_at from interaction_event_inbox i where i.status = 'PENDING' and i.post_id = ? and i.next_attempt_at <= ? and not exists (select 1 from interaction_event_inbox earlier where earlier.post_id = i.post_id and earlier.status = 'PENDING' and earlier.id < i.id and earlier.next_attempt_at > ?) order by i.id",
                (rs, n) -> new WindowEvent(rs.getLong(1), new InteractionEvent(rs.getString(2), rs.getString(3), rs.getString(4),
                        com.kuros.kurosbackend.interaction.event.InteractionType.valueOf(rs.getString(5)), rs.getLong(6))), postId, now, now);
    }

    /** 恢复前缀需要跨过退避时间读取所有 PENDING，顺序由 id 保证。 */
    public List<WindowEvent> pendingForPostIncludingBackoff(String postId) {
        return jdbc.query("select id, operation_id, post_id, user_id, operation_type, occurred_at from interaction_event_inbox where status = 'PENDING' and post_id = ? order by id",
                (rs, n) -> new WindowEvent(rs.getLong(1), new InteractionEvent(rs.getString(2), rs.getString(3), rs.getString(4),
                        com.kuros.kurosbackend.interaction.event.InteractionType.valueOf(rs.getString(5)), rs.getLong(6))), postId);
    }

    public WindowEvent findByOperationId(String operationId) {
        var rows = jdbc.query("select id, operation_id, post_id, user_id, operation_type, occurred_at from interaction_event_inbox where operation_id = ?",
                (rs, n) -> new WindowEvent(rs.getLong(1), new InteractionEvent(rs.getString(2), rs.getString(3), rs.getString(4),
                        com.kuros.kurosbackend.interaction.event.InteractionType.valueOf(rs.getString(5)), rs.getLong(6))), operationId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public long pendingCount() { Long n = jdbc.queryForObject("select count(*) from interaction_event_inbox where status = 'PENDING'", Long.class); return n == null ? 0 : n; }
    public long pausedCount() { Long n = jdbc.queryForObject("select count(*) from interaction_event_inbox where status = 'PAUSED'", Long.class); return n == null ? 0 : n; }
    public long pendingCountForPost(String postId) { Long n = jdbc.queryForObject("select count(*) from interaction_event_inbox where post_id = ? and status = 'PENDING'", Long.class, postId); return n == null ? 0 : n; }
    public int deleteAppliedBefore(LocalDateTime cutoff) {
        return jdbc.update("delete from interaction_event_inbox where status = 'APPLIED' and applied_at < ?", Timestamp.valueOf(cutoff));
    }
    public long oldestPendingAgeMs() {
        Timestamp oldest = jdbc.queryForObject("select min(received_at) from interaction_event_inbox where status = 'PENDING'", Timestamp.class);
        return oldest == null ? 0 : Math.max(0, System.currentTimeMillis() - oldest.getTime());
    }

    public record WindowEvent(long inboxId, InteractionEvent event) { }
}
