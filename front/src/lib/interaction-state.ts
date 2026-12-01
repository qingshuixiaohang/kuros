import type { QueryClient } from "@tanstack/react-query";

/**
 * 互动协调状态机共享的数据与纯函数（工单 #212：抽象通用交互协调器）。
 *
 * 点赞与收藏复用同一框架，但各自的缓存 key、操作记录、临时覆盖相互隔离，
 * 不共享同一条操作记录。本工单保持现状的「pending 布尔」两态；三态
 * （pending→confirmed→settled）流转是后续工单的范围，这里的键与记录结构
 * 已按 kind 隔离，后续可在此之上扩展状态字段。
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

/** 一次互动操作的临时覆盖记录（写入 React Query 缓存）。 */
export type InteractionOperation = {
  operationId: string;
  value: InteractionValue;
  previous: InteractionValue;
  pending: boolean;
};

export const interactionKey = (kind: InteractionKind, userId: string, postId: string) =>
  [`interaction-operation-${kind}`, userId, postId] as const;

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
 * 开始一次互动操作：即时写入临时覆盖，使界面立刻反馈，不等后端落库。
 *
 * 同一 kind 同帖在 pending 期间拒绝新操作（避免连续点击产生歧义）；不同 kind
 * 互不阻塞——点赞与收藏是独立记录，可同时进行。
 */
export function beginInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, current: InteractionValue, operationId: string) {
  const key = interactionKey(kind, userId, postId);
  if (client.getQueryData<InteractionOperation | null>(key)?.pending) return false;
  const value = nextValue(kind, current);
  client.setQueryData<InteractionOperation>(key, { operationId, value, previous: current, pending: true });
  return true;
}

/** 读取当前互动状态：临时覆盖优先，否则回退到基础值；pending 反映确认中。 */
export function readInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, fallback: InteractionValue) {
  const operation = client.getQueryData<InteractionOperation | null>(interactionKey(kind, userId, postId));
  return { ...(operation?.value ?? fallback), pending: operation?.pending ?? false };
}

/**
 * 用 APPLIED 权威数据落库：仅当当前临时覆盖仍是该操作编号时才写入。
 *
 * operationId 守卫挡住旧操作的确认响应覆盖新操作状态。APPLIED 快照按 kind
 * 只更新属于本互动的字段，其他互动字段沿用当前操作值——点赞确认不破坏收藏
 * 字段，收藏确认不破坏点赞字段，确保两类记录隔离。同时剥离接口信封字段
 * （如 postId），避免污染缓存。
 */
export function confirmInteraction(client: QueryClient, kind: InteractionKind, userId: string, postId: string, operationId: string, value: InteractionValue) {
  const key = interactionKey(kind, userId, postId);
  const operation = client.getQueryData<InteractionOperation | null>(key);
  if (operation?.pending && operation.operationId === operationId) {
    const current = operation.value;
    const merged: InteractionValue =
      kind === "like"
        ? { liked: value.liked, favorited: current.favorited, likeCount: value.likeCount, favoriteCount: current.favoriteCount }
        : { liked: current.liked, favorited: value.favorited, likeCount: current.likeCount, favoriteCount: value.favoriteCount };
    client.setQueryData<InteractionOperation>(key, { ...operation, value: merged, pending: false });
  }
}
