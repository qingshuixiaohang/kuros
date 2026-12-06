package com.kuros.kurosbackend.interaction.service;

import com.kuros.kurosbackend.interaction.domain.PostFavorite;
import com.kuros.kurosbackend.interaction.api.PostInteractionResponse;
import com.kuros.kurosbackend.interaction.domain.PostFavoriteId;
import com.kuros.kurosbackend.interaction.domain.PostLike;
import com.kuros.kurosbackend.interaction.domain.PostLikeId;
import com.kuros.kurosbackend.interaction.event.InteractionEvent;
import com.kuros.kurosbackend.interaction.redis.InteractionRedisStore;
import com.kuros.kurosbackend.interaction.repository.PostFavoriteRepository;
import com.kuros.kurosbackend.interaction.repository.PostLikeRepository;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

@Service
public class InteractionProjectionService {

    private final PostLikeRepository likeRepository;
    private final PostFavoriteRepository favoriteRepository;
    private final CommunityPostRepository postRepository;
    private final TransactionTemplate transactionTemplate;
    private final InteractionRedisStore redisStore;
    private final JdbcTemplate jdbc;
    private final InteractionCrashPoint crashPoint;
    private final InteractionEventInbox inbox;

    public InteractionProjectionService(PostLikeRepository likeRepository,
                                        PostFavoriteRepository favoriteRepository,
                                        CommunityPostRepository postRepository,
                                        TransactionTemplate transactionTemplate,
                                        InteractionRedisStore redisStore,
                                        JdbcTemplate jdbc,
                                        InteractionCrashPoint crashPoint,
                                        InteractionEventInbox inbox) {
        this.likeRepository = likeRepository;
        this.favoriteRepository = favoriteRepository;
        this.postRepository = postRepository;
        this.transactionTemplate = transactionTemplate;
        this.redisStore = redisStore;
        this.jdbc = jdbc;
        this.crashPoint = crashPoint;
        this.inbox = inbox;
    }

    public void apply(InteractionEvent event) {
        applyEvents(event.postId(), java.util.List.of(new InteractionEventInbox.WindowEvent(0, event)), false);
    }

    public void applyWindow(String postId, java.util.List<InteractionEventInbox.WindowEvent> events) {
        applyEvents(postId, events, true);
    }

    private void applyEvents(String postId, java.util.List<InteractionEventInbox.WindowEvent> events, boolean markInbox) {
        if (events.isEmpty()) return;
        transactionTemplate.execute(status -> {
            jdbc.queryForObject("select id from posts where id = ? for update", String.class, postId);
            java.util.List<InteractionEvent> fresh = new java.util.ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (var item : events) {
                InteractionEvent event = item.event();
                if (!postId.equals(event.postId())) throw new IllegalArgumentException("Window contains a different post");
                if (!seen.add(event.eventId())) continue;
                requireCompatible(event);
                if (!isApplied(event)) fresh.add(event);
            }
            var users = fresh.stream().map(InteractionEvent::userId).distinct().toList();
            java.util.Map<String, Boolean> likes = new java.util.HashMap<>(), favorites = new java.util.HashMap<>();
            java.util.Map<String, Boolean> initialLikes = new java.util.HashMap<>(), initialFavorites = new java.util.HashMap<>();
            java.util.Map<String, Long> likeTimes = new java.util.HashMap<>(), favoriteTimes = new java.util.HashMap<>();
            if (!users.isEmpty()) {
                jdbc.query("select user_id from post_likes where post_id = ? and user_id in (" + marks(users.size()) + ")",
                        (org.springframework.jdbc.core.RowCallbackHandler) rs -> likes.put(rs.getString(1), true), concat(postId, users));
                jdbc.query("select user_id from post_favorites where post_id = ? and user_id in (" + marks(users.size()) + ")",
                        (org.springframework.jdbc.core.RowCallbackHandler) rs -> favorites.put(rs.getString(1), true), concat(postId, users));
            }
            initialLikes.putAll(likes);
            initialFavorites.putAll(favorites);
            for (InteractionEvent event : fresh) {
                crashPoint.reached(InteractionCrashPoint.BEFORE_COMMIT, event.eventId());
                jdbc.update("insert into interaction_operations (operation_id, post_id, user_id, operation_type, applied_at) values (?, ?, ?, ?, ?)",
                        event.eventId(), postId, event.userId(), event.type().name(), LocalDateTime.now());
                boolean active = event.type() == com.kuros.kurosbackend.interaction.event.InteractionType.LIKE
                        || event.type() == com.kuros.kurosbackend.interaction.event.InteractionType.FAVORITE;
                var state = event.type().kind() == com.kuros.kurosbackend.interaction.event.InteractionKind.LIKE ? likes : favorites;
                state.put(event.userId(), active);
                if (active) {
                    var times = state == likes ? likeTimes : favoriteTimes;
                    times.put(event.userId(), event.occurredAt());
                }
            }
            persistRelations(postId, fresh, likes, favorites, initialLikes, initialFavorites, likeTimes, favoriteTimes);
            int likeDelta = delta(fresh, com.kuros.kurosbackend.interaction.event.InteractionKind.LIKE, likes, initialLikes);
            int favoriteDelta = delta(fresh, com.kuros.kurosbackend.interaction.event.InteractionKind.FAVORITE, favorites, initialFavorites);
            if (likeDelta != 0) postRepository.incrementLikeCountBy(postId, likeDelta);
            if (favoriteDelta != 0) postRepository.incrementFavoriteCountBy(postId, favoriteDelta);
            if (markInbox) inbox.markApplied(events.stream().map(InteractionEventInbox.WindowEvent::inboxId).toList());
            return fresh;
        });
        for (var item : events) crashPoint.reached(InteractionCrashPoint.AFTER_COMMIT, item.event().eventId());
        var cacheGroups = new java.util.LinkedHashMap<String, java.util.List<InteractionEvent>>();
        for (InteractionEvent event : events.stream().map(InteractionEventInbox.WindowEvent::event).toList())
            cacheGroups.computeIfAbsent(event.type().kind().name() + ":" + event.userId(), ignored -> new java.util.ArrayList<>()).add(event);
        for (var group : cacheGroups.values()) {
            InteractionEvent representative = group.getFirst();
            var kind = representative.type().kind();
            try {
                redisStore.invalidate(kind, postId, representative.userId());
                for (InteractionEvent event : group)
                    crashPoint.reached(InteractionCrashPoint.AFTER_INVALIDATE, event.eventId());
                rebuildLikes(kind, representative.userId());
                for (InteractionEvent event : group) {
                    jdbc.update("update interaction_operations set cache_pending = false where operation_id = ?", event.eventId());
                    jdbc.update("update interaction_failures set status = 'RESOLVED', updated_at = ? where operation_id = ? and post_id = ? and user_id = ? and operation_type = ?",
                            LocalDateTime.now(), event.eventId(), postId, event.userId(), event.type().name());
                }
            } catch (RuntimeException cacheFailure) {
                if (!markInbox) throw cacheFailure;
                org.slf4j.LoggerFactory.getLogger(InteractionProjectionService.class)
                        .warn("互动窗口已提交但缓存失效失败，等待 recoverPending：postId={} userId={}", postId, representative.userId(), cacheFailure);
            }
        }
    }

    private void persistRelations(String postId, java.util.List<InteractionEvent> events, java.util.Map<String, Boolean> likes,
                                  java.util.Map<String, Boolean> favorites, java.util.Map<String, Boolean> initialLikes,
                                  java.util.Map<String, Boolean> initialFavorites, java.util.Map<String, Long> likeTimes,
                                  java.util.Map<String, Long> favoriteTimes) {
        java.util.Set<String> affectedLikes = new java.util.HashSet<>(), affectedFavorites = new java.util.HashSet<>();
        for (InteractionEvent event : events) {
            if (event.type().kind() == com.kuros.kurosbackend.interaction.event.InteractionKind.LIKE) affectedLikes.add(event.userId());
            else affectedFavorites.add(event.userId());
        }
        for (String user : affectedLikes) {
            boolean before = Boolean.TRUE.equals(initialLikes.get(user)), after = Boolean.TRUE.equals(likes.get(user));
            if (!before && after) jdbc.update("insert into post_likes (user_id, post_id, created_at) values (?, ?, ?)", user, postId, LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(likeTimes.getOrDefault(user, System.currentTimeMillis())), java.time.ZoneId.systemDefault()));
            else if (before && !after) jdbc.update("delete from post_likes where post_id = ? and user_id = ?", postId, user);
        }
        for (String user : affectedFavorites) {
            boolean before = Boolean.TRUE.equals(initialFavorites.get(user)), after = Boolean.TRUE.equals(favorites.get(user));
            if (!before && after) jdbc.update("insert into post_favorites (user_id, post_id, created_at) values (?, ?, ?)", user, postId, LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(favoriteTimes.getOrDefault(user, System.currentTimeMillis())), java.time.ZoneId.systemDefault()));
            else if (before && !after) jdbc.update("delete from post_favorites where post_id = ? and user_id = ?", postId, user);
        }
    }

    private static int delta(java.util.List<InteractionEvent> events, com.kuros.kurosbackend.interaction.event.InteractionKind kind, java.util.Map<String, Boolean> finalStates, java.util.Map<String, Boolean> initialStates) {
        java.util.Set<String> users = events.stream().filter(e -> e.type().kind() == kind).map(InteractionEvent::userId).collect(java.util.stream.Collectors.toSet());
        int delta = 0;
        for (String user : users) {
            boolean initial = Boolean.TRUE.equals(initialStates.get(user));
            if (initial != Boolean.TRUE.equals(finalStates.get(user))) delta += Boolean.TRUE.equals(finalStates.get(user)) ? 1 : -1;
        }
        return delta;
    }

    private static String marks(int count) { return String.join(",", java.util.Collections.nCopies(count, "?")); }
    private static Object[] concat(String postId, java.util.List<String> users) { Object[] args = new Object[users.size() + 1]; args[0] = postId; for (int i = 0; i < users.size(); i++) args[i + 1] = users.get(i); return args; }

    public boolean isFailurePaused(String operationId) {
        return !jdbc.query("select operation_id from interaction_failures where operation_id = ? and status = 'PAUSED'",
                (rs, row) -> rs.getString(1), operationId).isEmpty();
    }

    public boolean isPostBlocked(String postId) {
        return !jdbc.query("select operation_id from interaction_failures where post_id = ? and status = 'PAUSED'",
                (rs, row) -> rs.getString(1), postId).isEmpty();
    }

    public boolean isApplied(InteractionEvent event) {
        return !jdbc.query("select operation_id from interaction_operations where operation_id = ? and post_id = ? and user_id = ? and operation_type = ?",
                (rs, row) -> rs.getString(1), event.eventId(), event.postId(), event.userId(), event.type().name()).isEmpty();
    }

    public void requireCompatible(InteractionEvent event) {
        var previous = jdbc.query("select post_id, user_id, operation_type from interaction_operations where operation_id = ?",
                (rs, row) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, event.eventId());
        if (!previous.isEmpty()) {
            String[] operation = previous.getFirst();
            if (!event.postId().equals(operation[0]) || !event.userId().equals(operation[1]) || !event.type().name().equals(operation[2])) {
                throw new com.kuros.kurosbackend.shared.exception.AuthRequestException("INTERACTION_OPERATION_CONFLICT", "操作编号已绑定其他互动");
            }
        }
    }

    public record Failure(String operationId, String postId, String userId, String type, long occurredAt,
                          String errorType, String status) { }

    public java.util.List<Failure> pendingFailures() {
        return jdbc.query("select operation_id, post_id, user_id, operation_type, occurred_at, error_type, status from interaction_failures where status <> 'RESOLVED' order by updated_at limit 100",
                (rs, row) -> new Failure(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getLong(5), rs.getString(6), rs.getString(7)));
    }

    public void recordFailure(InteractionEvent event, String errorType) {
        int changed = jdbc.update("update interaction_failures set status = 'PAUSED', error_type = ?, updated_at = ? where operation_id = ?",
                errorType, LocalDateTime.now(), event.eventId());
        if (changed == 0) {
            jdbc.update("insert into interaction_failures (operation_id, post_id, user_id, operation_type, occurred_at, error_type, status, updated_at) values (?, ?, ?, ?, ?, ?, 'PAUSED', ?)",
                    event.eventId(), event.postId(), event.userId(), event.type().name(), event.occurredAt(), errorType, LocalDateTime.now());
        }
    }

    public void pauseEvent(InteractionEvent event, long inboxId, String errorType) {
        transactionTemplate.execute(status -> {
            recordFailure(event, errorType);
            inbox.markPaused(inboxId);
            return null;
        });
    }

    public void resumeFailure(String operationId) {
        var events = jdbc.query("select post_id, user_id, operation_type, occurred_at from interaction_failures where operation_id = ? and status = 'PAUSED'",
                (rs, row) -> new InteractionEvent(operationId, rs.getString(1), rs.getString(2),
                        com.kuros.kurosbackend.interaction.event.InteractionType.valueOf(rs.getString(3)), rs.getLong(4)), operationId);
        if (events.isEmpty()) {
            throw new com.kuros.kurosbackend.shared.exception.ResourceNotFoundException("INTERACTION_FAILURE_NOT_FOUND", "待恢复任务不存在");
        }
        InteractionEvent event = events.getFirst();
        InteractionEventInbox.WindowEvent inboxEvent = inbox.findByOperationId(operationId);
        if (inboxEvent == null) { apply(event); return; }
        for (var pending : inbox.pendingForPostIncludingBackoff(event.postId())) {
            if (pending.inboxId() >= inboxEvent.inboxId()) break;
            applyWindow(event.postId(), java.util.List.of(pending));
        }
        applyWindow(event.postId(), java.util.List.of(inboxEvent));
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${app.interaction.cache-recovery-delay-ms:30000}")
    public void recoverPending() {
        var pending = jdbc.query("select operation_id, post_id, user_id, operation_type from interaction_operations where cache_pending = true order by applied_at limit 100",
                (rs, row) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)});
        for (String[] operation : pending) {
            redisStore.invalidate(com.kuros.kurosbackend.interaction.event.InteractionType.valueOf(operation[3]).kind(), operation[1], operation[2]);
            rebuildLikes(com.kuros.kurosbackend.interaction.event.InteractionType.valueOf(operation[3]).kind(), operation[2]);
            jdbc.update("update interaction_operations set cache_pending = false where operation_id = ?", operation[0]);
            jdbc.update("update interaction_failures set status = 'RESOLVED', updated_at = ? where operation_id = ? and post_id = ? and user_id = ? and operation_type = ?",
                    LocalDateTime.now(), operation[0], operation[1], operation[2], operation[3]);
        }
    }

    private void rebuildLikes(com.kuros.kurosbackend.interaction.event.InteractionKind kind, String userId) {
        if (kind == com.kuros.kurosbackend.interaction.event.InteractionKind.LIKE) {
            redisStore.recentLikes(userId, () -> likeRepository.findByUserIdOrderByCreatedAtDescPostIdDesc(
                    userId, org.springframework.data.domain.PageRequest.of(0, redisStore.likesMaxSize())));
        }
    }

    public record OperationResult(String status, PostInteractionResponse state) { }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public OperationResult findOperation(String operationId, String userId) {
        var posts = jdbc.query("select post_id from interaction_operations where operation_id = ? and user_id = ?",
                (rs, row) -> rs.getString(1), operationId, userId);
        if (posts.isEmpty()) {
            return new OperationResult("UNKNOWN", null);
        }
        String postId = posts.getFirst();
        var post = postRepository.findById(postId).orElseThrow();
        return new OperationResult("APPLIED", new PostInteractionResponse(postId, post.getLikeCount(),
                post.getFavoriteCount(), likeRepository.existsById(new PostLikeId(userId, postId)),
                favoriteRepository.existsById(new PostFavoriteId(userId, postId))));
    }

}
