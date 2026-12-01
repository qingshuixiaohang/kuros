import type { QueryClient } from "@tanstack/react-query";
import {
  beginInteraction,
  confirmInteraction,
  interactionKey,
  readInteraction,
  settleInteraction,
  type InteractionOperation,
  type InteractionStatus,
  type InteractionValue,
} from "./interaction-state";

/**
 * 点赞状态机（工单 #212 抽象、#213 三态流转为门面）。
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

/** readLike 的返回形态：在两字段值上暴露 pending 与真实 status，供组件区分降级态。 */
export type LikeRead = LikeValue & { pending: boolean; status: InteractionStatus };

export function readLike(client: QueryClient, userId: string, postId: string, fallback: LikeValue): LikeRead {
  const { liked, likeCount, pending, status } = readInteraction(client, "like", userId, postId, toFullLike(client, userId, postId, fallback));
  return { liked, likeCount, pending, status };
}

export function confirmLike(client: QueryClient, userId: string, postId: string, operationId: string, value: LikeValue) {
  confirmInteraction(client, "like", userId, postId, operationId, toFullLike(client, userId, postId, value));
}

/**
 * APPLIED 权威数据直写基础缓存并进入 settled 终态（工单 #213）。
 *
 * 与确认门面对应：confirmLike 让状态进入 confirmed（落库、临时覆盖保留），
 * settleLike 用 APPLIED 权威数据直写 post-interactions 基础缓存并移除临时
 * 覆盖。协调器在 APPLIED 到达后依次调用两者，完成三态流转。
 */
export function settleLike(client: QueryClient, userId: string, postId: string, operationId: string, value: LikeValue) {
  settleInteraction(client, "like", userId, postId, operationId, toFullLike(client, userId, postId, value));
}
