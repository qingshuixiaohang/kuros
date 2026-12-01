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
 * 临时覆盖的生命周期状态（工单 #213 三态）。
 *
 * - `pending`：已写入临时覆盖，提交与确认轮询进行中，界面以临时值反馈。
 * - `confirmed`：APPLIED 权威数据已落库（操作已持久化），临时覆盖仍保留，
 *   防止基础缓存回退到旧值造成界面闪回。
 * - `settled`：APPLIED 权威数据已直写基础缓存，临时覆盖移除，以服务端数据为准。
 */
export type InteractionStatus = "pending" | "confirmed" | "settled";

/** 一次互动操作的临时覆盖记录（写入 React Query 缓存）。 */
export type InteractionOperation = {
  operationId: string;
  value: InteractionValue;
  previous: InteractionValue;
  status: InteractionStatus;
};

export const interactionKey = (kind: InteractionKind, userId: string, postId: string) =>
  [`interaction-operation-${kind}`, userId, postId] as const;

/** 基础缓存键：与 community-queries 的 post-interactions 查询一致，承载服务端权威值。 */
export const interactionBaseKey = (userId: string, postId: string) =>
  ["post-interactions", postId, userId] as const;

/**
 * 计算某个 kind 翻转后的目标态：点赞翻转 liked 与 likeCount，收藏翻转
 * favorited 与 favoriteCount。各自只动自己那部分字段，另一部分原样保留。
 */
function nextValue(kind: InteractionKind, current: InteractionValue): InteractionValue {
  if (kind === "like") {
    return { liked: !current.liked, favorited: current.favorited, likeCount: Math.max(0, current.likeCount + (current.liked ? -1 : 1)), favoriteCount: current.favoriteCount };
  }
  return { liked: current.liked, favorited: !current.favorited, likeCount: current.likeCount, favoriteCount: Math.max(0, current.favoriteCount + (current.favorited ? -1 : 1)) };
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
 * 同一 kind 同帖在非终态（pending/confirmed）期间拒绝新操作（避免连续点击
 * 产生歧义）；settled 是终态，新操作可以正常开始。不同 kind 互不阻塞——
 * 点赞与收藏是独立记录，可同时进行。
 */
export function beginInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, current: InteractionValue, operationId: string) {
  const key = interactionKey(kind, userId, postId);
  const operation = client.getQueryData<InteractionOperation | null>(key);
  if (operation && operation.status !== "settled") return false;
  const value = nextValue(kind, current);
  client.setQueryData<InteractionOperation>(key, { operationId, value, previous: current, status: "pending" });
  return true;
}

/**
 * 读取当前互动状态：临时覆盖优先，否则回退到调用方传入的基础值。
 *
 * `pending` 对外暴露为布尔：仅当临时覆盖处于非终态（pending/confirmed）时为
 * true，settled（覆盖已移除）或无覆盖时为 false。这样组件沿用原「确认中」
 * 语义，无需感知三态内部细节。
 *
 * 注意：本函数只读临时覆盖与传入 fallback，不读共享的 post-interactions 基础
 * 缓存——该缓存由点赞与收藏共同写入（各自只更新自己的字段），若在此直接读会
 * 把另一类互动的字段漏进本类读取，破坏记录隔离。基础缓存的权威值由组件通过
 * 查询订阅作为 fallback 传入。
 */
export function readInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, fallback: InteractionValue) {
  const operation = client.getQueryData<InteractionOperation | null>(interactionKey(kind, userId, postId));
  if (!operation) return { ...fallback, pending: false };
  return { ...operation.value, pending: operation.status !== "settled" };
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
