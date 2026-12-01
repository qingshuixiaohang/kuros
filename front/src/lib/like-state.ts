import type { QueryClient } from "@tanstack/react-query";
import { beginInteraction, confirmInteraction, interactionKey, readInteraction, type InteractionOperation, type InteractionValue } from "./interaction-state";

/**
 * 点赞状态机（工单 #212 抽象后保留为门面）。
 *
 * 点赞与收藏复用通用 InteractionState 框架，点赞通过 likeKey 与其他互动隔离。
 * 点赞的业务语义保持两字段（liked / likeCount）；通用层以四字段
 * InteractionValue 存储，门面在读写时投影，保留点赞的领域视角。
 * 类型别名与导出名沿用原实现，组件与测试无需改动。
 */
export type LikeValue = { liked: boolean; likeCount: number };
export type LikeOperation = InteractionOperation;
export const likeKey = (userId: string, postId: string) => interactionKey("like", userId, postId);

/** 把点赞的两字段当前值 + 已有操作中其他互动字段，补成通用四字段值。 */
export function toFullLike(client: QueryClient, userId: string, postId: string, current: LikeValue): InteractionValue {
  const op = client.getQueryData<InteractionOperation | null>(likeKey(userId, postId));
  return {
    liked: current.liked,
    favorited: op?.value?.favorited ?? false,
    likeCount: current.likeCount,
    favoriteCount: op?.value?.favoriteCount ?? 0,
  };
}

export function beginLike(client: QueryClient, userId: string, postId: string, current: LikeValue, operationId: string) {
  return beginInteraction(client, "like", userId, postId, toFullLike(client, userId, postId, current), operationId);
}

export function readLike(client: QueryClient, userId: string, postId: string, fallback: LikeValue) {
  const { liked, likeCount, pending } = readInteraction(client, "like", userId, postId, toFullLike(client, userId, postId, fallback));
  return { liked, likeCount, pending };
}

export function confirmLike(client: QueryClient, userId: string, postId: string, operationId: string, value: LikeValue) {
  confirmInteraction(client, "like", userId, postId, operationId, toFullLike(client, userId, postId, value));
}
