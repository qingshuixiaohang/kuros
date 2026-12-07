# 0015. 互动事件使用独立持久化收件箱与墙钟窗口聚合

状态：已接受（实现阶段；真实 MySQL/Redis/RocketMQ 验证待 Docker 或 CI 执行）

## 背景

互动写路径已经通过 RocketMQ 将请求线程和 MySQL 写入解耦，但消费端仍然对每条消息执行一次独立投影事务：锁一次 `posts` 行、插入一条 `interaction_operations`、写一次关系行、更新一次计数列。热门帖子在一个短时间窗内收到大量点赞或收藏时，这些事务依旧在同一计数行上排队。

`MessageListenerOrderly` 的 `List<MessageExt> messages` 只是一次 broker 拉取的批次，受拉取参数限制，不是墙钟时间窗。按这个列表攒批无法覆盖跨多次拉取、间隔数百毫秒到达的同一帖事件；如果在返回 `SUCCESS` 前只在内存中攒批，进程崩溃还会丢事件。

## 决策

新增独立表 `interaction_event_inbox`，消费者先把事件持久化为 `PENDING`，事务提交后才向 RocketMQ 确认；由 `InteractionWindowAggregator` 按墙钟调度周期把同一 `post_id` 的 `PENDING` 事件合成一个业务事务：

- 每个帖子组只锁一次 `posts` 行；
- 在内存中按 `inbox.id` 顺序折叠每个用户的关系最终状态；
- 每种 kind 只执行一次计数增量更新（净变化为 0 时跳过）；
- 在同一事务内写入 `interaction_operations` 并标记 inbox 为 `APPLIED`；
- 事务提交后按用户去重失效缓存，失败保留 `cache_pending` 交给既有恢复任务。

`interaction_operations` 继续作为唯一“已应用账本”：行存在即 `APPLIED`，`findOperation` 语义不变。收件箱状态只有 `PENDING`、`APPLIED`、`PAUSED`；重试信息记录在 `attempts` 与 `next_attempt_at`，失败详情继续写 `interaction_failures`。

模式通过 `app.interaction.window.mode` 选择：

- `legacy`：保持逐消息投影，默认值；
- `window`：消费者写 inbox，聚合器按调度周期处理；
- `drain`：消费者写 inbox 后立即尝试该帖刷新；inbox 提交即 ack，刷新失败留给定时聚合器重试，仍保留 inbox 持久化与失败隔离。

V22 为 `interaction_event_inbox` 增加 `shard_id` 和 `(shard_id, status, next_attempt_at, id)` 索引。分片数由 `app.interaction.window.shard-count` 配置，帖子按 `post_id.hashCode()` 稳定路由；部署时所有实例必须使用相同分片数，否则同一帖子可能由不同实例使用不同锁键，破坏单帖互斥。调度器先取 `maxId` 快照，再查询确有到期可执行事件的分片，并向专用固定线程池并行提交分片任务；单个调度线程等待本轮任务结束后再进入下一轮。每个分片使用独立 Redis 锁 `lock:interaction-window-aggregator:shard:{shardId}`。每个帖子组仍是一个事务，整组失败后按事件前缀逐条提交，第一条失败事件按指数退避并将该帖阻塞为 `PAUSED`，其他帖子继续处理。

清理 `APPLIED` 行采用有序 ID 查询加 `IN` 删除的小批次循环，不使用数据库特有的 `DELETE ... ORDER BY ... LIMIT` 语法；批次由 `app.interaction.window.cleanup-batch-size` 控制。

## 备选与拒绝理由

- **继续逐消息投影**：实现最简单，但不能合并同一窗口内同一计数行的写入，热点行竞争没有变化。
- **复用 `interaction_operations` 作为收件箱**：该表的行存在语义是“已应用”，无法表达 `PENDING`、退避和 PAUSED；复用会污染确认契约。
- **只依赖 RocketMQ 重投**：没有独立可查询的失败状态，无法在 broker 消息过期后由管理员恢复；也不能表达按帖阻塞。
- **在 `MessageListenerOrderly` 的 `messages` 列表上批处理**：只覆盖一次拉取，不是墙钟窗口，且无法跨拉取合并。
- **Redis Stream / 定时批量落库**：需要额外的事件保留、重试和顺序机制，且偏离当前 RocketMQ 主线；仅作为对比方案保留在 `DESIGN-COMPARISON.md`。
- **数据库 claim/lease 分片**：当前用稳定 `post_id` 分片和分片级 Redis 锁隔离并行任务，暂不引入 inbox 行 claim/lease 状态与恢复协议。

## 影响与代价

- 写路径增加一次 inbox `INSERT`；聚合延迟由 `flush-interval-ms` 与调度抖动决定，默认 200ms 级别。
- 同一帖子组的事务持锁时间可能比单事件长，需要用 `batch-size`、组大小监控和对照测量控制；若实测退化，可切回 `legacy`。
- 失败帖子会积压 `PENDING` 行，需要监控 `interaction.window.pending.count`、`oldest.pending.age.ms`、`paused.count` 并配置告警。
- `shard-count` 是部署级一致性约束：滚动部署期间及所有同时运行实例必须使用相同值。修改分片数前应先停止旧配置实例，避免同帖跨锁并发。专用工作线程数与调度池分离，调度池保持 `spring.task.scheduling.pool.size=4`。
- 计数版本按每帖每 kind 每窗口递增一次；净变化为 0 时不递增，保持与对账版本围栏兼容。
- `APPLIED` inbox 行默认保留 7 天后由每日清理任务删除；`PENDING`/`PAUSED` 永不自动删除。
- 不改变 HTTP API、操作编号确认语义或 `PostInteractionResponse` 字段。

## 验证入口

- 正式规格：[interaction-window-aggregation](../specs/interaction-window-aggregation.md)
- 设计对比：任务工作区的 `DESIGN-COMPARISON.md`（设计过程文档，不随实现提交）
- 迁移与实现：`V21__interaction_event_inbox.sql`、`V22__interaction_event_inbox_shard.sql`、`InteractionEventInbox`、`InteractionWindowAggregator`、`InteractionProjectionService.applyWindow`
- 单元/H2：`InteractionEventInboxUnitTest`、`InteractionWindowAggregatorUnitTest`、`InteractionWindowProjectionUnitTest`
- 异步集成：`InteractionAsyncIntegrationTest` 的窗口用例
- 真实 broker/崩溃/对照测量：`InteractionRocketMQIntegrationTest`、`InteractionRocketMQWindowIntegrationTest`、`InteractionWindowBaselineMeasurementTest`（均需 Docker；当前环境未执行）
