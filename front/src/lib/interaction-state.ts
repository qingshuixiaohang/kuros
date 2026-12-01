import type { QueryClient } from "@tanstack/react-query";

/**
 * 互动协调状态机共享的数据与纯函数（工单 #213：三态流转与 APPLIED 直写清理）。
 *
 * 点赞与收藏复用同一框架，但各自的缓存 key、操作记录、临时覆盖相互隔离，
 * 不共享同一条操作记录。临时状态升级为三态生命周期：
 *
 * - `pending`（确认中，临时覆盖生效）
 * - `confirmed`（APPLIED 操作已落库，临时覆盖仍保留防闪回）
 * - `settled`（APPLIED 权威数据已直写基础缓存，临时覆盖移除，以服务端数据为准）
 *
 * `settled` 是终态：此时临时覆盖移除，基础缓存承载权威数据，用户可见状态与
 * 服务端一致。`UNKNOWN` 降级、有界保留、新操作取代是后续工单范围，本状态
 * 字段结构为其预留扩展空间。
 */

/** 互动种类：点赞与收藏共用同一状态机框架，记录各自隔离。 */
export type InteractionKind = "like" | "favorite";

/**
 * 互动权威值：后端 findOperation 返回的 MySQL 权威快照结构。
 *
 * 点赞与收藏的状态同处一份值，但本工单下每个 kind 各自读写自己那部分字段，
 * 互不污染——点赞操作不写 favorited/favoriteCount，收藏操作不写 liked/likeCount。
 * 计数为负数时兜底为 0，避免乐观增减的边界溢出。
 */
export type InteractionValue = {
  liked: boolean;
  favorited: boolean;
  likeCount: number;
  favoriteCount: number;
};

/**
 * 临时覆盖的生命周期状态（工单 #213 三态 + 工单 #214 UNKNOWN 降级）。
 *
 * - `pending`：已写入临时覆盖，提交与确认轮询进行中，界面以临时值反馈。
 * - `confirmed`：APPLIED 权威数据已落库（操作已持久化），临时覆盖仍保留，
 *   防止基础缓存回退到旧值造成界面闪回。
 * - `settled`：APPLIED 权威数据已直写基础缓存，临时覆盖移除，以服务端数据为准。
 * - `unknown`：确认预算耗尽后的降级态（工单 #214）。临时覆盖冻结、停止轮询，
 *   有界保留等待基础查询校准或超时清理。非终态但允许新操作取代。
 */
export type InteractionStatus = "pending" | "confirmed" | "settled" | "unknown";

/** 一次互动操作的临时覆盖记录（写入 React Query 缓存）。 */
export type InteractionOperation = {
  operationId: string;
  value: InteractionValue;
  previous: InteractionValue;
  status: InteractionStatus;
  /** 进入 UNKNOWN 的单调时间戳（毫秒）。仅 unknown 态有值，用于有界保留计时。 */
  unknownAt?: number;
};

export const interactionKey = (kind: InteractionKind, userId: string, postId: string) => [`interaction-operation-${kind}`, userId, postId] as const;

/** 基础缓存键：与 community-queries 的 post-interactions 查询一致，承载服务端权威值。 */
export const interactionBaseKey = (userId: string, postId: string) => ["post-interactions", postId, userId] as const;

/**
 * 计算某个 kind 翻转后的目标态：点赞翻转 liked 与 likeCount，收藏翻转
 * favorited 与 favoriteCount。各自只动自己那部分字段，另一部分原样保留。
 */
function nextValue(kind: InteractionKind, current: InteractionValue): InteractionValue {
  if (kind === "like") {
    return {
      liked: !current.liked,
      favorited: current.favorited,
      likeCount: Math.max(0, current.likeCount + (current.liked ? -1 : 1)),
      favoriteCount: current.favoriteCount,
    };
  }
  return {
    liked: current.liked,
    favorited: !current.favorited,
    likeCount: current.likeCount,
    favoriteCount: Math.max(0, current.favoriteCount + (current.favorited ? -1 : 1)),
  };
}

/**
 * 按 kind 从 APPLIED 权威值中取出属于本互动的字段，其余字段沿用当前操作值。
 *
 * 点赞确认只更新 liked/likeCount，收藏确认只更新 favorited/favoriteCount，
 * 确保两类记录互不污染。
 */
function mergeKind(kind: InteractionKind, current: InteractionValue, applied: InteractionValue): InteractionValue {
  return kind === "like"
    ? { liked: applied.liked, favorited: current.favorited, likeCount: applied.likeCount, favoriteCount: current.favoriteCount }
    : { liked: current.liked, favorited: applied.favorited, likeCount: current.likeCount, favoriteCount: applied.favoriteCount };
}

/**
 * 开始一次互动操作：即时写入临时覆盖，使界面立刻反馈，不等后端落库。
 *
 * 同一 kind 同帖在确认进行中（pending/confirmed）期间拒绝新操作（避免连续点击
 * 产生歧义）；settled 是终态、unknown 是降级态（工单 #214），两者都允许新操作
 * 开始——unknown 下的新操作直接以新值、新 operationId 取代当前覆盖，旧 UNKNOWN
 * 记录降级为历史、不再参与覆盖守卫，不阻塞用户操作。不同 kind 互不阻塞——
 * 点赞与收藏是独立记录，可同时进行。
 */
export function beginInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, current: InteractionValue, operationId: string) {
  const key = interactionKey(kind, userId, postId);
  const operation = client.getQueryData<InteractionOperation | null>(key);
  if (operation && (operation.status === "pending" || operation.status === "confirmed")) return false;
  const value = nextValue(kind, current);
  client.setQueryData<InteractionOperation>(key, { operationId, value, previous: current, status: "pending" });
  return true;
}

/**
 * 读取当前互动状态：临时覆盖优先，否则回退到调用方传入的基础值。
 *
 * `pending` 对外暴露为布尔：仅当临时覆盖处于非终态（pending/confirmed/unknown）
 * 时为 true，settled（覆盖已移除）或无覆盖时为 false。这样组件沿用原「确认中」
 * 语义，无需感知三态内部细节。
 *
 * `status` 暴露临时覆盖的真实生命周期状态（pending/confirmed/settled/unknown），
 * 让组件层能区分 UNKNOWN 降级态——pending 被折叠为布尔时，unknown 与 pending
 * 无法区分，与「unknown 冻结、停止轮询」的语义错位。无覆盖时以基础值为准，
 * status 报 settled（覆盖不存在即已稳定，由基础查询承载权威值）。
 *
 * 注意：本函数只读临时覆盖与传入 fallback，不读共享的 post-interactions 基础
 * 缓存——该缓存由点赞与收藏共同写入（各自只更新自己的字段），若在此直接读会
 * 把另一类互动的字段漏进本类读取，破坏记录隔离。基础缓存的权威值由组件通过
 * 查询订阅作为 fallback 传入。
 */
export function readInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, fallback: InteractionValue) {
  const operation = client.getQueryData<InteractionOperation | null>(interactionKey(kind, userId, postId));
  if (!operation) return { ...fallback, pending: false, status: "settled" as const };
  return { ...operation.value, pending: operation.status !== "settled", status: operation.status };
}

/**
 * 用 APPLIED 权威数据落库：仅当当前临时覆盖仍是该操作编号时才写入。
 *
 * operationId 守卫挡住旧操作的确认响应覆盖新操作状态。状态由 pending 推进到
 * confirmed——APPLIED 已落库，但临时覆盖仍保留（防闪回），等待 settle 直写
 * 基础缓存后才移除。APPLIED 快照按 kind 只更新属于本互动的字段，其他互动
 * 字段沿用当前操作值——点赞确认不破坏收藏字段，收藏确认不破坏点赞字段。
 */
export function confirmInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, operationId: string, value: InteractionValue) {
  const key = interactionKey(kind, userId, postId);
  const operation = client.getQueryData<InteractionOperation | null>(key);
  if (operation?.status !== "pending" || operation.operationId !== operationId) return;
  const merged = mergeKind(kind, operation.value, value);
  client.setQueryData<InteractionOperation>(key, { ...operation, value: merged, status: "confirmed" });
}

/**
 * 将 APPLIED 权威数据直写 post-interactions 基础缓存。
 *
 * 基础缓存是点赞与收藏共享的同一份权威值。若基础缓存尚不存在，用 APPLIED 的
 * 完整快照作为初始值——APPLIED 来自 MySQL 落库完成态，含两类互动的全部字段，
 * 是权威的；若基础缓存已存在，则按 kind 合并，只更新本 kind 的字段，其他互动
 * 字段沿用现有值，避免点赞/收藏互相污染。这是安全清理的数据写入原语：不依赖
 * staleTime、不判断新鲜度、不触发 refetch、不增加 Redis 查询。
 */
export function writeInteractionBase(client: QueryClient, kind: InteractionKind, userId: string, postId: string, value: InteractionValue) {
  const existing = client.getQueryData<InteractionValue | null>(interactionBaseKey(userId, postId));
  const next = existing ? mergeKind(kind, existing, value) : value;
  client.setQueryData<InteractionValue>(interactionBaseKey(userId, postId), next);
}

/**
 * APPLIED 权威数据直写基础缓存并进入终态 settled（工单 #213 核心）。
 *
 * 仅当当前临时覆盖仍是该操作编号（pending 或 confirmed，同一编号）时才执行——
 * operationId 守卫挡住旧操作的 APPLIED 响应覆盖新操作数据。直写后：
 *
 * 1. 将 APPLIED 权威数据（按 kind 合并，保留其他互动字段）写入
 *    post-interactions 基础缓存，供各视图订阅读取。
 * 2. 移除临时覆盖，状态进入 settled，用户可见状态以服务端数据为准。
 *
 * 安全清理的唯一依据是 APPLIED 权威数据直写成功，不依赖 staleTime、不判断
 * 数据新鲜度、不触发 refetch、不增加 Redis 查询。
 */
export function settleInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, operationId: string, value: InteractionValue) {
  const key = interactionKey(kind, userId, postId);
  const operation = client.getQueryData<InteractionOperation | null>(key);
  // operationId 守卫：仅当前覆盖仍是该操作编号时才写入。settled 是终态，
  // 同一编号重复 settle 幂等；编号不匹配（旧操作/新操作已取代）则整体拒绝。
  if (operation?.status === "settled") return;
  if (!operation || operation.operationId !== operationId) return;
  writeInteractionBase(client, kind, userId, postId, value);
  client.setQueryData<InteractionOperation | null>(key, null);
}

/**
 * 进入 UNKNOWN 降级态（工单 #214）：确认预算耗尽、结果未知。
 *
 * 仅当当前临时覆盖仍是该操作编号且处于 pending/confirmed（预算内未拿到 APPLIED）
 * 时生效——operationId 守卫挡住已被新操作取代的旧记录。覆盖冻结：临时值原样保留，
 * 状态推进到 unknown 并记录进入时刻 unknownAt，协调器据此做有界保留计时。UNKNOWN
 * 不判操作失败、不提示用户，只是停止轮询的降级等待。
 */
export function markUnknownInteraction(
  client: QueryClient,
  kind: InteractionKind,
  userId: string,
  postId: string,
  operationId: string,
  at: { unknownAt: number },
) {
  const key = interactionKey(kind, userId, postId);
  const operation = client.getQueryData<InteractionOperation | null>(key);
  if (!operation || operation.operationId !== operationId) return;
  if (operation.status !== "pending" && operation.status !== "confirmed") return;
  client.setQueryData<InteractionOperation>(key, { ...operation, status: "unknown", unknownAt: at.unknownAt });
}

/**
 * 由后续基础查询校准 UNKNOWN 覆盖（工单 #214）。
 *
 * UNKNOWN 窗口内，用户刷新、导航或其它视图触发的基础查询会带回服务端权威值。
 * 本函数用该值校准当前 UNKNOWN 覆盖：
 *
 * - 服务端值与临时状态一致：APPLIED 权威数据直写基础缓存并移除临时覆盖，进入
 *   settled——用户可见状态与服务端一致，无需再等确认。
 * - 服务端值与临时状态不一致：以服务端为准清理——不写本 kind 的乐观值，仅移除
 *   临时覆盖，基础缓存已承载服务端权威值。
 * - `expired`：超过最大保留时长仍未校准，强制以服务端为准清理，不判操作失败、
 *   不提示用户。清理判据是「服务端值是否可读」，为后续乱序场景保留接口。
 *
 * `serverValue` 为 null 表示基础缓存缺失、没有服务端权威值可依据。此时仅移除
 * 临时覆盖、不写基础缓存——超时清理以服务端为准，不得把冻结的乐观值当权威写回，
 * 否则基础缓存会被未确认的乐观值污染。清理后该状态回退到基础查询的实际值，由
 * 后续基础查询自然回填。
 *
 * 仅当当前覆盖仍是该操作编号且处于 unknown 时生效；编号不匹配（已被新操作取代）
 * 的校准被 operationId 守卫整体拒绝。
 */
export function calibrateInteraction(
  client: QueryClient,
  kind: InteractionKind,
  userId: string,
  postId: string,
  operationId: string,
  serverValue: InteractionValue | null,
  options: { expired?: boolean } = {},
): boolean {
  const key = interactionKey(kind, userId, postId);
  const operation = client.getQueryData<InteractionOperation | null>(key);
  if (operation?.status !== "unknown" || operation.operationId !== operationId) return false;
  // 先移除临时覆盖：基础缓存写入会触发 post-interactions 更新通知，协调器订阅
  // 回调依赖覆盖已移除才能识别「已清理」结束，避免重入递归。
  client.setQueryData<InteractionOperation | null>(key, null);
  // 无服务端值：基础缓存缺失，仅移除覆盖、不写基础缓存。冻结的乐观值不是权威，
  // 写入会污染基础缓存——让后续基础查询自然回填。
  if (!serverValue) return true;
  const consistent = kindConsistent(kind, operation.value, serverValue);
  // 一致：APPLIED 权威数据直写基础缓存（含本 kind 字段，其他互动字段沿用现有值）。
  // 不一致：基础缓存已承载服务端权威值，无需再写。
  // 超时强制清理（expired）：无论是否一致，都以服务端值为权威直写基础缓存——
  // 冻结的覆盖只是乐观值，服务端值才是清理判据，不判操作失败。
  if (consistent || options.expired) writeInteractionBase(client, kind, userId, postId, serverValue);
  return true;
}

/** 服务端值与临时覆盖在该 kind 的字段上是否一致。 */
function kindConsistent(kind: InteractionKind, overlay: InteractionValue, serverValue: InteractionValue): boolean {
  return kind === "like"
    ? overlay.liked === serverValue.liked && overlay.likeCount === serverValue.likeCount
    : overlay.favorited === serverValue.favorited && overlay.favoriteCount === serverValue.favoriteCount;
}
