## Problem Statement

用户在帖子列表（Feed）、帖子详情和个人中心对帖子执行点赞或收藏时，前端已有点赞的乐观更新（点击后立即反馈，不等后端落库），但收藏没有——收藏点击后界面不变，靠轮询到 Redis 互动状态落库后才更新。更关键的是，收藏的轮询确认每次访问约 6 次 Redis 操作，10 秒超时最坏 25 次请求，高频轮询放大了 Redis 读取压力；点赞的确认虽然只查 MySQL 操作记录、不打 Redis，但状态机只有 `pending` 两态，确认成功后临时状态无限保留（`gcTime: Infinity`），且 `invalidateQueries` 触发的 refetch 可能读到 Redis 旧数据覆盖本地值。用户连续点赞、取消点赞或确认响应乱序时，旧操作结果可能干扰新状态。本地临时状态没有明确的生命周期边界——何时创建、何时覆盖服务端数据、何时清理、结果未知（UNKNOWN）时如何收敛，都没有可验证的业务规则。

## Solution

将收藏统一到点赞的乐观更新与操作编号确认机制：收藏也通过操作编号 `submit` + `fetchOperation` 确认，复用同一套前端交互状态机框架，消除收藏高频轮询 Redis 的问题。前端临时状态改为三态：`pending`（确认中）→ `confirmed`（APPLIED 操作已落库）→ `settled`（APPLIED 权威数据已写入基础缓存，临时覆盖可安全移除）。安全清理仅依据 APPLIED 返回的 MySQL 权威数据直写基础缓存，不依赖 staleTime、不判断数据新鲜度、不增加 Redis 查询、不触发 refetch。确认采用有限预算，预算耗尽进入 `UNKNOWN` 降级，有界保留（独立配置，不绑定 staleTime），窗口内由基础查询校准，超时以服务端为准清理且不判操作失败。点赞与收藏的数据和操作记录各自隔离，复用状态机框架但不共享记录。后端顺序保护保持现状，前端补齐乱序、连续操作、账号切换的边界验证。

## User Stories

1. 作为用户，我希望点击点赞或收藏后界面立即变化，不等待 RocketMQ 消费、MySQL 持久化和 Redis 缓存失效完成，以便获得即时反馈。
2. 作为用户，我希望点赞和收藏的反馈行为一致，避免收藏点击后界面无反应、要等落库后才变化。
3. 作为用户，我希望在 Feed 流、帖子详情和个人中心看到一致的点赞与收藏状态，不因页面不同而状态不一致。
4. 作为用户，我希望异步操作尚未确认期间，服务端返回的旧数据不覆盖我刚刚点击产生的新临时状态。
5. 作为用户，我连续点赞又取消、或连续取消又点赞时，希望界面状态与我的最后一次操作一致，不被中间操作的确认结果干扰。
6. 作为用户，我希望确认请求的响应乱序到达时，旧操作的结果不会覆盖新操作的状态。
7. 作为用户，我希望操作结果在合理时间内确认完成，不会因为确认失败而陷入无限等待。
8. 作为用户，当我在结果未知（UNKNOWN）的帖子上继续点赞或取消时，希望新操作能正常生效，不被旧的未知状态阻塞。
9. 作为用户，我希望页面切换或刷新后，已确认的互动状态不丢失、也不需要我重新点击。
10. 作为用户，我希望账号切换后，前一个账号的临时互动状态不会串到当前账号。
11. 作为管理员，我希望收藏确认不再高频访问 Redis，避免因确认轮询放大存储压力。
12. 作为管理员，我希望点赞与收藏的确认统一走操作记录确认，消除收藏侧对 Redis 互动状态的重复查询。
13. 作为开发者，我希望本地临时状态有明确的生命周期和清理条件，不依赖 React Query 的 `gcTime` 作为唯一业务清理机制。
14. 作为开发者，我希望安全清理临时覆盖的条件可验证、可测试，不依赖数据新鲜度的主观判断。
15. 作为开发者，我希望点赞与收藏的状态机复用同一框架，但各自的数据和操作记录保持隔离，避免互相污染。
16. 作为运维人员，我希望确认预算和 UNKNOWN 保留时长可独立配置，便于按部署环境调整。

## Implementation Decisions

- **收藏统一到操作编号确认**：收藏的写操作改为与点赞同构的 `submit`（携带操作编号，后端返回 202 受理）+ `fetchOperation`（按操作编号确认）路径，替代当前轮询 `fetchPostInteractions` 的确认方式。后端 `interaction_operations` 机制已支持收藏操作编号，无需新增后端机制。
- **状态机框架复用、记录隔离**：前端 `LikeCoordinator`/`LikeState` 抽象为通用交互协调器（如 `InteractionCoordinator`/`InteractionState`），支持点赞与收藏。`InteractionValue` 含 `liked`、`favorited`、`likeCount`、`favoriteCount`。点赞与收藏的缓存 key、操作记录、临时覆盖各自隔离，不共享同一操作记录，避免两个互动状态互相污染。保持各自业务语义，不抽取过度抽象。
- **三态临时状态**：临时状态从两态（`pending` 布尔）升级为三态——`pending`（确认中，临时覆盖生效）、`confirmed`（APPLIED 操作已落库，临时覆盖仍保留防闪回）、`settled`（APPLIED 权威数据已写入基础缓存，临时覆盖移除，以服务端数据为准）。
- **安全清理依据 APPLIED 权威数据**：APPLIED 确认返回的 `state` 直接来自 MySQL 落库完成态（`posts`、`post_likes`、`post_favorites` 表），不经 Redis，是权威快照。确认成功后，用该权威数据直接写入 `post-interactions` 基础缓存，进入 `settled`，移除临时覆盖。**不判断 staleTime、不判断数据新鲜度、不触发 refetch**。当前 `confirmLike` 成功后的 `invalidateQueries` refetch 路径移除，消除 refetch 读到 Redis 旧数据覆盖本地值的窗口。
- **防旧响应覆盖**：写入基础缓存时复用现有 `operationId` 匹配守卫——仅当前临时覆盖的 operationId 与 APPLIED 返回的 operationId 一致时才写入。旧操作的 APPLIED 响应因编号不匹配被拒绝，无法覆盖新操作数据。
- **有限确认预算**：确认轮询设最大预算（沿用点赞现有 3 轮退避 `[500, 1500, 3000]`），预算内查询到 APPLIED 即确认。预算耗尽进入 `UNKNOWN` 降级，**不再无限重试**。
- **UNKNOWN 有界保留与校准**：`UNKNOWN` 状态下临时覆盖冻结（停止轮询），有界保留，最大保留时长**独立配置**（不绑定 staleTime）。窗口内由后续基础查询（用户刷新、导航、其他视图触发）校准：基础查询值与临时状态一致则进入 `settled`；不一致则以服务端为准清理。超时仍未校准，强制以服务端为准清理，**不判操作失败、不提示用户**。
- **新操作取代 UNKNOWN**：`UNKNOWN` 状态下用户继续点赞或取消时，新操作直接写入新值、新 operationId，取代当前 UNKNOWN，旧 UNKNOWN 记录降级为历史、不再参与覆盖守卫。不阻塞用户操作。
- **连续操作与乱序保护**：沿用现有 operationId 匹配 + 后端顺序消息保护（同一帖子按 postId 分区顺序消费）。前端补齐验证：提交响应乱序、消费乱序、确认响应乱序、旧操作清理新状态、账号切换场景。不引入 generation 等新架构。
- **账号切换隔离**：缓存 key 含 userId、localStorage 按用户隔离，账号切换时协调器重建，旧账号 pending 操作不串入新账号，保持现状。
- **确认请求去重**：同一 postId 的确认 job 互斥（沿用现有 `jobs` Map 守卫），焦点续跑有节流（沿用 5 秒节流），避免重复续跑和请求放大。收藏统一后确认路径与点赞一致，不新增去重机制。
- **后端无新机制**：后端不新增接口、不新增表、不改变顺序消费与幂等逻辑。仅验证收藏复用操作编号后 `findOperation` 返回的 APPLIED 数据为 MySQL 权威快照、批量状态查询不退化。

## Testing Decisions

- **以外部行为和端到端可见结果为主**：不把状态机内部私有字段作为唯一断言，断言用户可见的交互状态和后端权威数据。
- **Seam 1 — 前端交互协调状态机（主，Vitest 单元层）**：直接测 `InteractionCoordinator` + `InteractionState` 纯函数层。覆盖：三态 `pending→confirmed→settled` 流转；APPLIED 权威数据直写基础缓存后进入 `settled`；确认预算耗尽进入 UNKNOWN；UNKNOWN 有界保留与超时清理；UNKNOWN 状态下新操作取代；连续点赞/取消不被旧确认覆盖；确认响应乱序的 operationId 守卫；点赞与收藏记录隔离；账号切换不串。现有 `like-state.test.ts`、`like-coordinator.test.ts` 为 prior art。
- **Seam 2 — 后端确认集成（Testcontainers / H2 集成层）**：验证收藏复用操作编号后，`findOperation` 返回的 APPLIED `state` 为 MySQL 权威数据、批量状态查询 `findStatesFor` 不退化。复用现有 `PostInteractionService` 集成测试为 prior art，不新增 seam。
- **回归现有行为**：点赞乐观更新即时反馈、Feed 批量点赞状态查询（非 N+1）、版本围栏计数读取、空值哨兵、计数不入详情缓存等现有行为不退化。
- **测量验证**：收藏统一后，收藏确认不再访问 Redis 计数键，确认请求数与 Redis 操作数从现状（10 秒 25 次请求、约 6 次 Redis/请求）降为与点赞一致（3 轮 MySQL 操作记录确认、零 Redis）。

## Out of Scope

- 引入服务端推送（SSE、WebSocket）替代轮询确认。
- 引入 Caffeine、HeavyKeeper 等热点治理或本地缓存新中间件。
- generation 代次机制或新的乱序保护架构（仅验证现有 operationId + 顺序消息保护）。
- 后端互动写路径、RocketMQ 消费、幂等逻辑的改造。
- 互动计数实时源与 Redis 版本栅栏的改造。
- 搜索索引与缓存一致性（PR #210 已覆盖的范围）。
- 生产部署容量与 Redis 压力的最终承诺，需结合目标环境测量。

## Further Notes

本 spec 基于对当前前后端代码的实际测量：点赞确认纯 MySQL 零 Redis（每次 4 张表查询），收藏确认每次约 6 次 Redis 操作、10 秒超时最坏 25 次请求。统一后收藏确认改为操作记录确认，Redis 读取压力归零。安全清理的唯一依据是 APPLIED 返回的 MySQL 权威快照，该快照在 `findOperation` 中直接查 `posts`、`post_likes`、`post_favorites` 表，不经 Redis，满足"不能仅凭一次状态查询就断定成功、不依赖 staleTime 判断正确性"的约束。相关 ADR：0004（互动异步化）、0009（互动计数读边界）。
