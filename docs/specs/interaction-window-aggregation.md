# Interaction Window Aggregation

## Problem Statement

The asynchronous interaction path moves work off the HTTP request thread, but each RocketMQ message still runs its own `InteractionProjectionService.apply` transaction. For one hot post, every event locks the same `posts` row, inserts an `interaction_operations` row, writes a relationship row and updates the same counter row. A burst of likes or favorites therefore serializes on the same InnoDB row even though the request threads are already decoupled.

`MessageListenerOrderly` receives a batch of messages from one broker pull; that batch is not a wall-clock window. It can span unrelated posts, and events for the same post can arrive across multiple pulls. Buffering only in memory would lose events if the process dies before RocketMQ acknowledges the message.

## Solution

Persist each event to an independent `interaction_event_inbox` before acknowledging it, then have a scheduled `InteractionWindowAggregator` fold all `PENDING` events for the same `post_id` into one business transaction per wall-clock cycle.

The consumer sequence is:

1. Parse the RocketMQ message into `InteractionEvent`.
2. For `window` and `drain` modes, insert the event with `status='PENDING'`, `attempts=0`, `next_attempt_at=now`, `received_at=now`.
3. Return `SUCCESS` only after the insert commits.
4. Leave `legacy` mode on the existing per-message projection path.

The aggregator sequence is:

1. Take a snapshot of the maximum pending inbox id so events arriving during the run stay for the next window.
2. Query distinct active `shard_id` values containing due, executable `PENDING` rows at or below the snapshot. This query uses the same `PAUSED` failure and earlier-backoff exclusions as the due-row query, so empty or fully blocked shards are not locked.
3. Submit one task per active shard to the dedicated fixed worker pool. Each task acquires only `lock:interaction-window-aggregator:shard:{shardId}`, reads rows for that shard ordered by inbox id, and groups rows by `post_id`. The single scheduled method waits for every shard task before returning, so fixed-delay scheduling applies backpressure between rounds.
4. For each group, call `InteractionProjectionService.applyWindow(postId, events)` in one MySQL transaction: lock the post row once, fold per-user final states, write relationship rows once per changed user, update each counter kind once with the net delta, insert `interaction_operations`, and mark the inbox rows `APPLIED`.
5. After commit, invalidate Redis keys by `(kind, postId, userId)`, rebuild the recent-likes list, clear `cache_pending`, and resolve matching failure records. Cache failures leave `cache_pending=true` for the existing recovery job.

## User Stories

1. As a user, I want repeated likes or favorites to converge to the correct relationship state and counter value even when several events arrive in one window.
2. As a user, I want a like followed by an unlike in the same window to leave no relationship row and no counter change.
3. As an operator, I want each event to be durable in MySQL before RocketMQ acknowledges it, so a consumer crash does not lose an accepted interaction.
4. As an operator, I want a failed event to be retried with backoff, then isolated as `PAUSED` for that post without stopping the whole queue.
5. As an administrator, I want to inspect and resume a paused interaction failure using the existing failure endpoint.
6. As an operator, I want a feature flag to roll back from window projection to the existing per-message path without changing the API.
7. As an operator, I want pending count, oldest pending age, paused count and flush duration metrics so I can decide whether window mode is healthy.

## Implementation Decisions

### Inbox schema

`V21__interaction_event_inbox.sql` creates:

- `id BIGINT AUTO_INCREMENT` primary key, used as the monotonic per-post arrival order because the ordered consumer inserts serially;
- `operation_id VARCHAR(36) NOT NULL UNIQUE`, providing append idempotency;
- `post_id`, `user_id`, `operation_type`, `occurred_at` copied from the event;
- `status` with `PENDING`, `APPLIED`, `PAUSED`;
- `attempts`, `next_attempt_at`, `received_at`, `applied_at`;
- indexes on `(status, next_attempt_at, id)` and `(post_id, status, id)`;
- `V22` adds `shard_id INT NOT NULL DEFAULT 0` and `(shard_id, status, next_attempt_at, id)` for due-row shard scans. Existing rows migrate into shard 0; newly appended rows use deterministic `(postId.hashCode() & 0x7fffffff) % shardCount` routing.

The unique constraint is handled by catching `DuplicateKeyException` and comparing `post_id`, `user_id`, and `operation_type`; a different business identity raises `INTERACTION_OPERATION_CONFLICT`. Different `occurred_at` values for the same operation are treated as a duplicate.

### Modes and configuration

The mode is selected by `app.interaction.window.mode` (`APP_INTERACTION_WINDOW_MODE`), default `legacy`.

| Property | Default | Meaning |
|---|---:|---|
| `app.interaction.window.mode` | `legacy` | `legacy`, `window`, or `drain` |
| `app.interaction.window.flush-interval-ms` | `200` | fixed delay between aggregator runs |
| `app.interaction.window.batch-size` | `500` | maximum due inbox rows read per query |
| `app.interaction.window.lock-ttl-seconds` | `30` | Redis shard-level lock TTL, renewed while that shard is processed |
| `app.interaction.window.max-attempts` | `3` | failures before an event is marked `PAUSED` |
| `app.interaction.window.retention-days` | `7` | days to keep `APPLIED` inbox rows; `PENDING`/`PAUSED` are never deleted |
| `app.interaction.window.shard-count` | `16` | stable `post_id` shard count; all concurrently running instances must match |
| `app.interaction.window.worker-threads` | `4` | fixed worker count for shard aggregation; separate from the scheduler pool |
| `app.interaction.window.cleanup-batch-size` | `500` | maximum rows selected per retention-delete batch |

`InteractionWindowSettingsValidator` fails application startup when async interaction is disabled but a non-`legacy` mode is configured, or when `shard-count`, `worker-threads`, or `cleanup-batch-size` is less than 1. `InteractionWindowMode.parse` is the single parser for all mode values. `InteractionInboxCleanup` deletes only `APPLIED` rows older than the retention cutoff on a daily schedule.

### Consumer and inbox

`InteractionStreamConfig` uses `DefaultMQPushConsumer` and `MessageListenerOrderly`; it does not use a Spring Cloud Stream function binding. In window/drain modes it appends to `interaction_event_inbox` and does not call `projection.isPostBlocked` per message. An append failure returns `SUSPEND_CURRENT_QUEUE_A_MOMENT`; a duplicate operation id is absorbed by the unique constraint. `AFTER_INBOX_COMMIT` is an `InteractionCrashPoint` seam used by the crash harness after the inbox insert.

`drain` calls `aggregator.flushPost(postId)` after append as a best-effort immediate apply. It acquires the same shard-level Redis lock used by the scheduled worker for that post's shard. Because the inbox insert has already committed, the consumer acknowledges the message even if this flush fails; the scheduled aggregator retries the row. The scheduled aggregator still runs for `window`; both paths share the shard lock.

### Projection

`InteractionProjectionService.applyWindow` and the legacy `apply` path share `applyEvents`:

- lock `posts` once per group;
- reject a window containing a different post;
- de-duplicate event ids and skip events already present in `interaction_operations`;
- load existing relationship states for involved users;
- insert operation rows and compute final per-user states;
- insert/delete only changed relationship rows;
- compute net delta per kind and call `incrementLikeCountBy` / `incrementFavoriteCountBy` once each if non-zero;
- mark inbox rows `APPLIED` in the same transaction when invoked from the window path;
- after commit, invalidate caches by `(kind, userId)`, rebuild recent likes, clear `cache_pending`, and resolve failure rows.

The legacy path keeps the three existing crash seams: `BEFORE_COMMIT`, `AFTER_COMMIT`, and `AFTER_INVALIDATE`.

### Failure handling and recovery

When a whole group fails, the aggregator retries events individually in inbox-id order. Events before the first failure commit; the failing event gets an attempt increment and a capped exponential backoff (`500ms` doubling, capped at `60s`). At `max-attempts`, `InteractionProjectionService.pauseEvent` writes the `interaction_failures` row and marks the inbox row `PAUSED` in one transaction. A paused post is excluded from later aggregator batches and blocks later events for that post.

`resumeFailure(operationId)` keeps the existing administrator entry point. It loads the paused failure, finds its inbox row, applies any earlier pending rows for the same post first, then applies the paused event and marks its inbox row `APPLIED`; applying the event resolves the failure row through the normal post-commit path.

`interaction_operations` remains the applied ledger. `findOperation` still returns `UNKNOWN` until the window transaction commits, then returns `APPLIED` with the MySQL-authoritative interaction snapshot.

### Observability

Micrometer metrics registered by the aggregator:

- `interaction.window.pending.count`
- `interaction.window.oldest.pending.age.ms`
- `interaction.window.paused.count`
- `interaction.window.flush.duration`
- `interaction.window.groups.applied`
- `interaction.window.events.applied`
- `interaction.window.groups.failed`

Each completed shard logs its shard id, snapshot max id, applied group and event counts, largest group, failure count and duration. A shard skipped because another instance owns its lock is logged at debug level; task submission rejection during executor shutdown is logged as a warning, and already submitted tasks are awaited.

## Testing Decisions

- H2 unit tests cover inbox append idempotency and conflict handling, due-time filtering, net-change folding, kind separation, replay idempotency, rollback keeping inbox `PENDING`, pause-event atomicity, recovery ordering and failure-record idempotency.
- `InteractionAsyncIntegrationTest` covers the highest no-broker seam: inbox append, `applyWindow`, relation/counter final state, and `findOperation` remaining MySQL-authoritative.
- `InteractionRocketMQIntegrationTest` covers the existing legacy real-broker path and crash recovery; `InteractionRocketMQWindowIntegrationTest` is gated by `-Dkuros.it.rocketmq=true` and currently covers window-mode delivery and repeated messages. Its window-commit crash boundary remains an explicit TODO; no crash-safety claim is made for that test until it is implemented and run. These require Docker and are not run in a machine without a Docker daemon.
- `InteractionWindowBaselineMeasurementTest` is gated by `-Dkuros.it.bench=true`; only the legacy baseline scenario exists. A window-vs-legacy comparison and result files remain to be completed; no measurement result is claimed.
- Crash harness seams `AFTER_INBOX_COMMIT`, `BEFORE_COMMIT`, `AFTER_COMMIT`, and `AFTER_INVALIDATE` are wired; `AFTER_COMMIT` fires per event in a window. A process exit code of 86 marks an intentional halt.

## Out of Scope

- No HTTP API or response-contract change.
- No transactional outbox for the broker send path.
- No inbox row claim/lease protocol; shard-level Redis locks coordinate each stable shard across instances.
- Changing `shard-count` requires a coordinated deployment in which old and new shard-count configurations do not run concurrently.
- No change to the Redis-first read path or the count-reconciliation truth model.
- No production capacity, throughput or latency claims without measured comparison data.
- No repair of broker retention loss; `interaction_bindings` is not an outbox.

## Further Notes

Window mode trades a bounded projection delay for fewer hot-row updates. The delay is a recovery/visibility bound, not an SLA. If a group is large or a post is hot enough that the group transaction holds the row lock too long, reduce `batch-size`, monitor group sizes and compare with `legacy` before enabling it in production.

The inbox adds storage and cleanup responsibility. `PAUSED` rows and their failure records require operator action through the existing admin endpoints; deleting or manually replaying inbox rows without preserving order can violate the per-post state sequence.
