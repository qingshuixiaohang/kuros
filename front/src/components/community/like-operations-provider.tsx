"use client";

import { createContext, useContext, useEffect, useRef, type ReactNode } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useCommunityDemo } from "@/components/community/community-interactions";
import { fetchFavoriteOperation, fetchLikeOperation, submitFavoriteOperation, submitLikeOperation } from "@/lib/api";
import { DEFAULT_UNKNOWN_RETENTION_MS, InteractionCoordinator } from "@/lib/interaction-coordinator";
import { favoriteKey, readFavorite, toFullFavorite, type FavoriteValue } from "@/lib/favorite-state";
import { likeKey, readLike, toFullLike, type LikeValue } from "@/lib/like-state";

type Manager = { userId: string; like: InteractionCoordinator; favorite: InteractionCoordinator };
const Context = createContext<React.RefObject<Manager | null> | null>(null);

export function LikeOperationsProvider({ children, unknownRetentionMs = DEFAULT_UNKNOWN_RETENTION_MS }: { children: ReactNode; unknownRetentionMs?: number }) {
  const { user, notify } = useCommunityDemo();
  const client = useQueryClient();
  const manager = useRef<Manager | null>(null);
  const userId = user?.id;
  useEffect(() => {
    if (!userId) return;
    const storage = {
      getItem: (key: string) => window.localStorage.getItem(key),
      setItem: (key: string, value: string) => window.localStorage.setItem(key, value),
    };
    const like = new InteractionCoordinator(
      client,
      "like",
      userId,
      { submit: submitLikeOperation, query: fetchLikeOperation },
      storage,
      undefined,
      () => notify("点赞未受理，请稍后重试"),
      unknownRetentionMs,
    );
    const favorite = new InteractionCoordinator(
      client,
      "favorite",
      userId,
      { submit: submitFavoriteOperation, query: fetchFavoriteOperation },
      storage,
      undefined,
      () => notify("收藏未受理，请稍后重试"),
      unknownRetentionMs,
    );
    manager.current = { userId, like, favorite };
    like.restore();
    favorite.restore();
    let lastResume = 0;
    const resume = () => {
      if (Date.now() - lastResume < 5000) return;
      lastResume = Date.now();
      like.resume();
      favorite.resume();
    };
    window.addEventListener("focus", resume);
    window.addEventListener("pointerdown", resume);
    return () => {
      like.stop();
      favorite.stop();
      if (manager.current?.like === like && manager.current?.favorite === favorite) manager.current = null;
      window.removeEventListener("focus", resume);
      window.removeEventListener("pointerdown", resume);
    };
  }, [client, userId, notify, unknownRetentionMs]);
  return <Context.Provider value={manager}>{children}</Context.Provider>;
}

export function useSharedLike(postId: string, fallback: LikeValue) {
  const { user } = useCommunityDemo();
  const manager = useContext(Context);
  const client = useQueryClient();
  if (!manager) throw new Error("useSharedLike must be used inside LikeOperationsProvider");
  const userId = user?.id ?? "guest";
  // useQuery 订阅该缓存键，驱动临时覆盖变化时重新渲染；状态由 readLike 直接读缓存。
  useQuery({
    queryKey: likeKey(userId, postId),
    queryFn: () => null,
    enabled: false,
    initialData: null,
    gcTime: Infinity,
  });
  const read = readLike(client, userId, postId, fallback);
  return {
    ...read,
    start: () => {
      if (manager.current?.userId !== userId || !user || !postId) return false;
      const { liked, likeCount } = read;
      return manager.current.like.start(postId, toFullLike(client, userId, postId, { liked, likeCount }));
    },
  };
}

/**
 * 收藏共享状态（工单 #212：收藏接入乐观更新 + 操作编号确认）。
 *
 * 与点赞同构：点击后即时反馈，确认走操作编号，零 Redis。收藏记录与点赞隔离，
 * 各自独立缓存 key 与协调器。
 */
export function useSharedFavorite(postId: string, fallback: FavoriteValue) {
  const { user } = useCommunityDemo();
  const manager = useContext(Context);
  const client = useQueryClient();
  if (!manager) throw new Error("useSharedFavorite must be used inside LikeOperationsProvider");
  const userId = user?.id ?? "guest";
  // useQuery 订阅该缓存键，驱动临时覆盖变化时重新渲染；状态由 readFavorite 直接读缓存。
  useQuery({
    queryKey: favoriteKey(userId, postId),
    queryFn: () => null,
    enabled: false,
    initialData: null,
    gcTime: Infinity,
  });
  const read = readFavorite(client, userId, postId, fallback);
  return {
    ...read,
    start: () => {
      if (manager.current?.userId !== userId || !user || !postId) return false;
      const { favorited, favoriteCount } = read;
      return manager.current.favorite.start(postId, toFullFavorite(client, userId, postId, { favorited, favoriteCount }));
    },
  };
}

/**
 * 收藏接入的共享封装（工单 #214 审查：消除 Feed 与详情页的重复改写）。
 *
 * 把收藏交互的登录检查、提示文案与 disable 条件收敛到一处：两处组件复用，
 * 不再各写一遍「登录后请再次收藏 / 收藏暂不可用，请稍后重试」与
 * `disabled={favorite.pending}`。`start` 已封装乐观提交，组件只需绑定点击事件。
 */
export function useFavoriteInteraction(postId: string, fallback: FavoriteValue) {
  const { user, requestLogin, notify } = useCommunityDemo();
  const favorite = useSharedFavorite(postId, fallback);
  function start() {
    requestLogin(() => {
      try {
        if (!user) {
          notify("登录后请再次收藏");
          return;
        }
        if (!favorite.start()) notify("收藏暂不可用，请稍后重试");
      } catch (error) {
        notify(error instanceof Error ? error.message : "操作失败，请稍后重试");
      }
    });
  }
  return { ...favorite, start };
}
