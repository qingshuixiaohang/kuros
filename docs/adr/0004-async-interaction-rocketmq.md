# 0004. 用 RocketMQ 受理互动并顺序落库

日期：2026-09-21

状态：已接受。受理与恢复契约按 #185 和 #188 的实现更新。

## 背景

假设 100 个用户同时给同一篇帖子点赞。每个人对应不同的点赞关系，但帖子点赞数都在同一行。逐请求同步提交时，这些更新会争同一个数据库行锁。同一用户的防重锁挡不住不同用户之间的竞争。

原方案先更新 Redis 关系与计数，投递失败时同步写 MySQL。跨 Redis 和 RocketMQ 的先写后发留下了进程中断的窗口。发送结果不明时，如果同步执行当前操作，又提交了相反操作，原消息随后到达就可能把关系改回去。后续可靠性改造将业务变更统一交给落库事务，异步发送失败时向客户端暴露受理结果。原始方案保留在[实施规格](../specs/async-interaction-rocketmq.md)和[实现复盘](../learning/11-interaction-async-rocketmq.md)中。

## 当前决策

1. **受理。** 异步模式下，请求验证帖子已发布，按用户、帖子和互动类别（点赞或收藏）加 Redis 临时互斥锁。有操作编号的请求在 MySQL 中把编号绑定到用户、帖子和具体操作，再同步等待 RocketMQ 发送确认。收到 `SEND_OK` 后可确认已受理。在业务事务提交前，入口不更新 Redis 中的互动状态和计数。
2. **应用。** 生产者按帖子 ID 选队列，消费者按队列顺序处理。关系变更、帖子计数和已应用记录在同一个 MySQL 事务提交。同一操作编号重复消费不会再次变更业务数据。提交后失效 Redis 缓存，失败时保留待失效标记供恢复任务重试。帖子详情通过读取端口获取点赞和收藏计数，定期校准用于修补计数偏差。见 [ADR 0009](0009-post-interaction-read-boundary.md) 和[计数校准复盘](../learning/24-periodic-interaction-count-reconciliation.md)。
3. **同步模式。** 只有关闭 `app.interaction.async.enabled` 才选择同步业务写路径。带操作编号的请求先应用，成功后仍返回 `202` 和操作编号。不带编号的旧接口在同步应用后返回 `200` 和互动状态。异步模式下的拒绝或未知都直接返回对应错误。

## 接口结果

`POST /api/v1/interaction-operations` 和携带 `Idempotency-Key` 的旧点赞、收藏写接口采用同一操作编号契约。下表描述异步模式下的结果。

| 提交结果 | HTTP 响应 | 含义 |
| --- | --- | --- |
| 已受理 | `202`，附操作编号 | Broker 已确认发送，应用事务可能仍在等待消费。 |
| 明确未受理 | `503 INTERACTION_NOT_ACCEPTED` | 本次提交被明确拒绝，例如首次发送时发现 Topic 无路由，或入口互斥锁未取得。 |
| 投递结果未知 | `503 INTERACTION_DELIVERY_UNKNOWN` | 例如等待发送响应超时，消息可能已经到达。客户端应先用原编号查询或重试，再提交相反操作。如果同一操作编号的投递结果已经未知，即使 Broker 明确拒绝本次重试，接口仍报告投递结果未知。 |

操作查询按当前用户和操作编号读取 MySQL。查到已提交的应用记录时返回 `APPLIED`，并附读取当时的互动状态和计数。查不到时返回 `UNKNOWN`，排队中的操作也可能得到这个结果。旧接口未携带 `Idempotency-Key` 时，异步受理后返回 `200` 和数据库快照，快照可能仍是投递前的值。请求和响应定义见 [API 契约](../api-contract.md#6-评论与互动)。

## 代价与验证边界

同帖操作在正常异步消费路径上排队，减少请求线程对热点计数行的直接竞争。分到同一队列的不同帖子也会等待。验证性能收益需要在相同负载下对照同步与异步模式，分别测量 HTTP 响应延迟、应用延迟和最终计数。

单 Broker 的受理确认以 `SYNC_FLUSH` 为前提，副本容灾需要额外部署保障。管理员可从持久失败记录恢复对应的暂停任务。若其他已受理但未消费的消息被 Broker 清理，操作绑定记录缺少可用于有序重放的信息，这些操作可能一直查到 `UNKNOWN`。现有真实 Broker 测试通过删除并重建 Topic 验证消息消失后的行为，保留期计时和 CommitLog 清理尚未实测。恢复流程及测试范围见[互动可靠性说明](../interaction-reliability.md)。

[受理实现](../../kuros-backend/src/main/java/com/kuros/kurosbackend/interaction/service/InteractionAcceptanceService.java) · [应用与查询实现](../../kuros-backend/src/main/java/com/kuros/kurosbackend/interaction/service/InteractionProjectionService.java)。
