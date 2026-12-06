# 互动受理和恢复的边界

适用范围为 #185、#188 与互动窗口聚合的后端变更。HTTP 入口不使用 transactional outbox。
RocketMQ 单 Broker 的确认以 `SYNC_FLUSH` 为前提；Compose 中已设置该值，其他部署必须自行保证相同配置。
同步发送只有 `SEND_OK` 才表示已确认，刷盘超时或连接中断等结果不明的情况返回未知。单 Broker 的确认不提供副本容灾。

操作编号通过数据库唯一约束绑定用户、帖子和操作类型。发送结果明确拒绝时会清除本次新建的未受理绑定；
异常或未知时保留绑定。绑定不是消息发送 Outbox：它不自动转发尚未确认的操作。关系、计数及已应用记录在同一事务中提交；
提交后 Redis 失效失败时，数据库保留待失效标记，由恢复任务继续处理。操作查询只向所属用户报告 `APPLIED` 或 `UNKNOWN`，
已提交业务不会因缓存故障被报告为失败。

绑定在发送之前写入 MySQL，明确拒绝后再删除；因此该路径不改变点赞、收藏及计数业务数据，但不满足
“Broker 不可用时完全没有 MySQL 写入”的严格字面要求。绑定写入与清除之间若进程中断，记录会保留以避免操作编号被错误重用。
请求还使用 Redis 临时互斥锁，虽然不会在投递前修改互动关系或计数缓存，也不满足“完全不写共享 Redis”的严格字面要求。
同一用户对同一互动的结果未知时，客户端应先用原操作编号确认或重试，再提交相反操作；当前服务端没有持久顺序号来阻止
客户端在未知操作完成前提交新操作。

客户端确认语义：点赞由 LikeCoordinator 按操作编号轮询 `APPLIED`；收藏旧接口只保证「已受理」，前端
`useFavoriteMutation` 在受理后轮询单帖互动读接口，确认关系态到达目标值后再失效视图缓存（10 秒未确认按失败提示）。
真实全栈联调曾观察到写请求返回后立即重取读到 `favoriteCount=0` 而 `favorited=true` 的投影中间态。

缓存失效与读取回填由版本键围栏协调：读路径先取版本、再读数据库，最后由 Lua 在版本未变时写入；
失效先递增版本再删除缓存。提交前读到旧值、提交后才回填的请求会被拒绝并重新读取，不会把旧快照装回缓存。
覆盖点赞计数、用户近期点赞窗口、点赞/收藏状态、收藏计数和对账修正。点赞计数与窗口版本键不设 TTL（沿用原有行为）；
收藏计数版本键同样不设 TTL；状态版本键在失效时设置与状态缓存一致的 TTL。
仍然存在的可见窗口只有「读请求在提交前已经完成并返回旧值」——这是读取先于写入的正常时序，不属于回填污染。
并发快照验证见 `InteractionMySqlIntegrationTest` 的收藏状态、收藏计数、对账旧真相用例，以及既有的点赞计数与窗口用例。

原生 RocketMQ 顺序消费者在失败时暂停队列，达到重试阈值后将任务和错误类型保存在 `interaction_failures` 中。
管理员可通过 `GET /api/v1/admin/interaction-failures` 查看未解决任务，通过
`POST /api/v1/admin/interaction-failures/{operationId}/retry` 从保存的记录恢复该任务；同帖消费在任务暂停期间被阻止。
失败会写入服务日志，运维应监控该表的 `PAUSED` 记录及 RocketMQ 消费积压。数据库不可用导致无法记录失败时，
消费者继续暂停并记录日志，不确认该消息。

## 窗口聚合模式（window / drain）

适用范围为 `app.interaction.window.mode` 的 `window` 与 `drain` 分支；默认 `legacy` 保持逐消息路径不变。

- 消费者先向 `interaction_event_inbox` 插入 `PENDING` 行，插入提交后才返回 `SUCCESS`；重复投递由 `operation_id` 唯一约束吸收，业务身份不一致返回冲突，不确认该消息。
- `InteractionWindowAggregator` 按墙钟周期取 `PENDING` 且 `next_attempt_at <= now` 的行，按 `post_id` 分组，每组一个事务。组内先按 `inbox.id` 折叠每个用户的关系最终状态，再按 kind 计算净变化，计数列每个 kind 最多更新一次。
- 每组事务内写 `interaction_operations` 并把对应 inbox 行标记 `APPLIED`；事务提交后才失效 Redis，并清理 `cache_pending`。缓存失效失败不回滚已提交的业务，保留 `cache_pending=true` 由 `recoverPending()` 继续处理。
- 整组失败后按事件前缀逐条提交；第一条失败事件累加 `attempts` 并设置 `next_attempt_at`，达到 `max-attempts` 后通过 `pauseEvent` 在同一事务内写入 `interaction_failures(PAUSED)` 并标记 inbox 行 `PAUSED`。该帖后续事件保持 `PENDING`，聚合器跳过该帖子，其他帖子继续处理。
- `drain` 在消费者 `append` 后立即调用 `flushPost(postId)` 做一次尽力应用；`append` 已提交即安全 ack，即使本次应用失败也由定时聚合器重试，不靠 broker 重投阻塞队列。`window` 由定时调度触发；两者共用 Redis 单飞锁。
- 运维应监控 `interaction.window.pending.count`、`interaction.window.oldest.pending.age.ms`、`interaction.window.paused.count` 和 `interaction.window.flush.duration`。`PAUSED` 帖子的恢复仍使用上面的管理员入口；恢复前会先应用该帖更早的 PENDING 行，保持同帖顺序。
- 该模式增加一次 inbox `INSERT` 和最长约一个调度周期的投影延迟；不改变 HTTP API、操作编号 `APPLIED`/`UNKNOWN` 语义或 `PostInteractionResponse` 字段。真实 MySQL/Redis/RocketMQ 崩溃与对照测量需要 Docker/CI，本机未执行。

## Broker 侧消息清理：已实测的边界

失败任务本身的数据保存在 MySQL，可在原消息过期后由管理员恢复。但如果故障持续超过 Broker 保留期，
同一队列中**其他已受理但尚未消费**的消息也可能过期。绑定表不保存可安全重建这些消息的顺序，
因此不能保证这些操作最终应用或按原顺序重放；#185 的已受理请求最终可跟踪验收在此场景不成立。
不能仅依据已保存的失败任务宣布整个队列恢复。记录中的旧事件也不得在绕过暂停屏障的情况下手工重新投递。

`InteractionRocketMQIntegrationTest#已受理消息被Broker清理后不会从绑定表恢复` 已用真实 Broker 验证该边界：
操作 A 持续失败进入 `PAUSED`，同队列操作 B 已受理但未消费；删除并重建 Topic、重置消费位点并重建消费者，
使 B 的 ConsumeQueue 条目真实消失。随后 A 从 MySQL 失败记录恢复为 `APPLIED`，B 保持 `UNKNOWN`，C 经真实 Broker
消费成功证明链路可用。

局限：测试用删除/重建 Topic 让消息条目消失，代替等待保留期计时器与 CommitLog 滚动清理；结论相同，但保留期
配置本身仍未实测。测试环境若改为等待保留时间，必须确认对应文件确实被清理，单纯等待不保证活动文件被删除。

可选后续方案是持久保存所有已确认或结果未知的待处理操作及其可靠顺序，并在恢复时重投或按该顺序处理；
若要保证入口提交与待发送记录原子一致，需要另行评估 transactional outbox 及其与“Broker 明确拒绝时不受理”语义的取舍。
此方案不属于本次实现。现有定向测试覆盖数据库重复投递、旧消息重放、权限、缓存失效失败、真实 Broker 重试、
队列暂停恢复、无路由拒绝、独立消费进程三边界崩溃及 Broker 侧消息清理。
