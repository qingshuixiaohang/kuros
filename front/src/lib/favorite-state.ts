import type { QueryClient } from "@tanstack/react-query";
import {
  beginInteraction,
  confirmInteraction,
  interactionKey,
  readInteraction,
  type InteractionOperation,
  type InteractionStatus,
  type InteractionValue,
} from "./interaction-state";

/**
 * 收藏状态机（工单 #212：收藏接入操作编号确认，与点赞同构）。
 *
 * 收藏通过 favoriteKey 与点赞隔离，复用通用 InteractionState 框架。收藏的
 * 业务语义保持两字段（favorited / favoriteCount）；通用层以四字段存储，
 * 门面在读写时投影，保留收藏的领域视角。
 */
export type FavoriteValue = { favorited: boolean; favoriteCount: number };
export type FavoriteOperation = InteractionOperation;
export const favoriteKey = (userId: string, postId: string) => interactionKey("favorite", userId, postId);

/** 把收藏的两字段当前值补成通用四字段值。
 * 收藏记录与点赞隔离——收藏缓存不拥有点赞字段，liked/likeCount 恒为基线值。 */
export function toFullFavorite(_client: QueryClient, _userId: string, _postId: string, current: FavoriteValue): InteractionValue {
  return { liked: false, favorited: current.favorited, likeCount: 0, favoriteCount: current.favoriteCount };
}

export function beginFavorite(client: QueryClient, userId: string, postId: string, current: FavoriteValue, operationId: string) {
  return beginInteraction(client, "favorite", userId, postId, toFullFavorite(client, userId, postId, current), operationId);
}

/** readFavorite 的返回形态：在两字段值上暴露 pending 与真实 status，供组件区分降级态。 */
export type FavoriteRead = FavoriteValue & { pending: boolean; status: InteractionStatus };

export function readFavorite(client: QueryClient, userId: string, postId: string, fallback: FavoriteValue): FavoriteRead {
  const { favorited, favoriteCount, pending, status } = readInteraction(client, "favorite", userId, postId, toFullFavorite(client, userId, postId, fallback));
  return { favorited, favoriteCount, pending, status };
}

export function confirmFavorite(client: QueryClient, userId: string, postId: string, operationId: string, value: FavoriteValue) {
  confirmInteraction(client, "favorite", userId, postId, operationId, toFullFavorite(client, userId, postId, value));
}
