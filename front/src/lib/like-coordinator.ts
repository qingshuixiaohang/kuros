import type { QueryClient } from "@tanstack/react-query";
import { type InteractionOperationResult } from "./api";
import { InteractionCoordinator } from "./interaction-coordinator";
import { likeKey, toFullLike, type LikeOperation, type LikeValue } from "./like-state";

/**
 * 点赞协调器（工单 #212 抽象后保留为门面）。
 *
 * 点赞与收藏复用通用 InteractionCoordinator 框架；点赞通过 kind="like" 与其他
 * 互动的缓存 key、操作记录、临时覆盖隔离。导出名与构造签名沿用原实现，
 * 组件与测试无需改动。
 */
type Transport = {
  submit: (id: string, postId: string, liked: boolean, signal: AbortSignal) => Promise<unknown>;
  query: (id: string, signal: AbortSignal) => Promise<InteractionOperationResult>;
};

export class LikeCoordinator {
  private readonly inner: InteractionCoordinator;

  constructor(
    private client: QueryClient,
    private userId: string,
    api: Transport,
    storage: Pick<Storage, "getItem" | "setItem">,
    delays = [500, 1500, 3000],
    onRejected: () => void = () => {},
  ) {
    this.inner = new InteractionCoordinator(client, "like", userId, api, storage, delays, onRejected);
  }

  restore() {
    this.inner.restore();
  }

  start(postId: string, value: LikeValue, id = crypto.randomUUID()) {
    return this.inner.start(postId, toFullLike(this.client, this.userId, postId, value), id);
  }

  resume() {
    this.inner.resume();
  }

  wait(postId: string) {
    return this.inner.wait(postId);
  }

  stop() {
    this.inner.stop();
  }
}

export type { LikeOperation, LikeValue };
export { likeKey };
